/*
 * Dual Speaker player, shared by the join page (iPhone / any browser) and
 * the Android app's "Join a room".
 *
 * Plays the room's sound packets (Opus, 10 ms each) from its own small
 * buffer, gently speeding up or slowing down (by under 1 %, not audible) to
 * hold that buffer at a target that follows how steady the network is. That
 * way the delay stays constant and can't build up.
 *
 * Needs window["opus-decoder"] (opus-decoder.min.js).
 */
(function (global) {
  "use strict";

  var WORKLET = [
    "class DualPlayer extends AudioWorkletProcessor {",
    "  constructor() { super(); this.cap = 48000 * 4; this.L = new Float32Array(this.cap); this.R = new Float32Array(this.cap);",
    "    this.w = 0; this.r = 0; this.primed = false; this.target = 3840; this.adj = 0; this.tick = 0; this.ratio = 48000 / sampleRate;",
    "    this.port.onmessage = (e) => { const d = e.data;",
    "      if (d.reset) { this.w = 0; this.r = 0; this.primed = false; this.adj = 0; return; }",
    "      if (d.target) { this.target = d.target; return; }",
    "      const l = d.l, r = d.r, n = l.length, cap = this.cap;",
    "      if (this.w - this.r + n > cap - 256) this.r = this.w + n - this.target;",
    "      for (let i = 0; i < n; i++) { const k = (this.w + i) % cap; this.L[k] = l[i]; this.R[k] = r[i]; }",
    "      this.w += n; }; }",
    "  process(inputs, outputs) {",
    "    const oL = outputs[0][0], oR = outputs[0][1] || outputs[0][0], n = oL.length, cap = this.cap;",
    "    const buffered = this.w - this.r;",
    "    if (!this.primed) { if (buffered >= this.target) this.primed = true;",
    "      else { oL.fill(0); oR.fill(0); this.report(buffered); return true; } }",
    "    let excess = buffered - this.target;",
    "    if (excess > 12000) { this.r = this.w - this.target; excess = 0; }",
    "    if (excess > 960) this.adj = 0.006; else if (excess < -960) this.adj = -0.004; else if (Math.abs(excess) < 240) this.adj = 0;",
    "    const step = this.ratio * (1 + this.adj);",
    "    for (let i = 0; i < n; i++) {",
    "      const i0 = Math.floor(this.r), f = this.r - i0;",
    "      if (i0 + 1 >= this.w) { this.primed = false; for (; i < n; i++) { oL[i] = 0; oR[i] = 0; } break; }",
    "      const a = i0 % cap, b = (i0 + 1) % cap;",
    "      oL[i] = this.L[a] + (this.L[b] - this.L[a]) * f; oR[i] = this.R[a] + (this.R[b] - this.R[a]) * f;",
    "      this.r += step; }",
    "    this.report(this.w - this.r); return true; }",
    "  report(b) { if (++this.tick % 40 === 0) this.port.postMessage({ buffered: b / 48 }); }",
    "}",
    "registerProcessor('dual-player', DualPlayer);"
  ].join("\n");

  /**
   * actx: a running AudioContext (48 kHz if possible).
   * opts.sendDelay(ms): called every second with how far behind the main phone this plays.
   * opts.getRtt(): round trip (s) through the cloud relay, when there is no peer connection.
   */
  function DualPlayer(actx, opts) {
    this.actx = actx; this.opts = opts || {};
    this.node = null; this.ready = null; this.decoder = null;
    this.bufferedMs = 0; this.packetMode = false; this.ch = null;
    this.targetTimer = null; this.statsTimer = null;
  }

  DualPlayer.prototype.ensure = function () {
    var self = this;
    if (!self.ready) {
      var url = URL.createObjectURL(new Blob([WORKLET], { type: "application/javascript" }));
      self.ready = self.actx.audioWorklet.addModule(url).then(function () {
        self.node = new AudioWorkletNode(self.actx, "dual-player", { numberOfInputs: 0, numberOfOutputs: 1, outputChannelCount: [2] });
        self.node.connect(self.actx.destination);
        self.node.port.onmessage = function (e) { if (e.data && e.data.buffered != null) self.bufferedMs = e.data.buffered; };
      });
    }
    if (!self.decoder) self.decoder = new global["opus-decoder"].OpusDecoder();
    return Promise.all([self.ready, self.decoder.ready]);
  };

  /** Start playing packets from a data channel. Resolves once sound can flow. */
  DualPlayer.prototype.playPackets = function (ch, pc) {
    var self = this;
    self.packetMode = true;
    self.ch = ch;
    var expected = -1, lastN = 480, arrivals = [];
    return self.ensure().then(function () {
      if (self.ch !== ch) return;
      self.actx.resume();
      self.node.port.postMessage({ reset: true });
      ch.onmessage = function (e) {
        if (self.ch !== ch || !(e.data instanceof ArrayBuffer) || e.data.byteLength < 9) return;
        var v = new DataView(e.data), sq = v.getUint32(0), ts = v.getUint32(4);
        arrivals.push(performance.now() - ts / 48);
        if (arrivals.length > 600) arrivals.shift();
        if (expected >= 0) {
          var gap = (sq - expected) | 0;
          if (gap < 0) return;                                   // arrived too late: already played past it
          for (var g = 0; g < gap && g < 10; g++) {               // lost: fill with silence to keep time
            var zl = new Float32Array(lastN), zr = new Float32Array(lastN);
            self.node.port.postMessage({ l: zl, r: zr }, [zl.buffer, zr.buffer]);
          }
        }
        expected = (sq + 1) >>> 0;
        var out;
        try { out = self.decoder.decodeFrame(new Uint8Array(e.data, 8)); } catch (err) { return; }
        var n = out && out.samplesDecoded;
        if (!n) return;
        lastN = n;
        var l = out.channelData[0].slice(0, n), r = (out.channelData[1] || out.channelData[0]).slice(0, n);
        self.node.port.postMessage({ l: l, r: r }, [l.buffer, r.buffer]);
      };
      // buffer target = how unsteady the network is (95th percentile of lateness) + a little
      clearInterval(self.targetTimer);
      self.targetTimer = setInterval(function () {
        if (arrivals.length < 50) return;
        var min = Infinity, i;
        for (i = 0; i < arrivals.length; i++) if (arrivals[i] < min) min = arrivals[i];
        var late = arrivals.map(function (a) { return a - min; }).sort(function (a, b) { return a - b; });
        var ms = Math.max(40, Math.min(400, late[Math.floor(late.length * 0.95)] + 15));
        self.node.port.postMessage({ target: Math.round(ms * 48) });
      }, 1000);
      self.watch(pc);
    });
  };

  /** Measure how far behind the main phone this plays, and report it every second. */
  DualPlayer.prototype.watch = function (pc) {
    var self = this;
    clearInterval(self.statsTimer);
    var lastDelay = 0, lastCount = 0, recent = [];
    var send = function (jb, rtt) {
      // typical values when the browser doesn't report one, so the main phone always gets a number
      if (self.packetMode) jb = self.bufferedMs / 1000 + 0.03;     // our buffer + encoding
      var ms = Math.round(((jb == null ? 0.12 : jb) + (rtt == null ? 0.08 : rtt) / 2) * 1000 + 60);
      recent.push(ms); if (recent.length > 3) recent.shift();
      var sorted = recent.slice().sort(function (a, b) { return a - b; });
      self.opts.sendDelay && self.opts.sendDelay(sorted[Math.floor(sorted.length / 2)]);   // median: ignore spikes
    };
    if (!pc) {
      // through the cloud relay: two legs (main phone -> relay -> here), each about one of our round trips / 2
      self.statsTimer = setInterval(function () {
        var r = self.opts.getRtt ? self.opts.getRtt() : null;
        send(null, r == null ? null : r * 2);
      }, 1000);
      return;
    }
    var tune = function () {
      try {
        pc.getReceivers().forEach(function (r) {
          try { if ("jitterBufferTarget" in r) r.jitterBufferTarget = 0; } catch (e) {}
          try { if ("playoutDelayHint" in r) r.playoutDelayHint = 0; } catch (e) {}
        });
      } catch (e) {}
    };
    tune();
    self.statsTimer = setInterval(function () {
      tune();
      if (!pc.getStats) { send(null, null); return; }
      pc.getStats().then(function (rep) {
        var rtt = null, jb = null, selected = null;
        rep.forEach(function (x) { if (x.type === "transport" && x.selectedCandidatePairId) selected = x.selectedCandidatePairId; });
        rep.forEach(function (x) {
          if (x.type === "inbound-rtp" && (x.kind === "audio" || x.mediaType === "audio") && x.jitterBufferEmittedCount) {
            var dd = x.jitterBufferDelay - lastDelay, dc = x.jitterBufferEmittedCount - lastCount;
            if (dc > 0 && dd >= 0) jb = dd / dc;
            lastDelay = x.jitterBufferDelay; lastCount = x.jitterBufferEmittedCount;
          }
          if (x.type === "candidate-pair" && x.currentRoundTripTime != null &&
              (x.id === selected || (x.state === "succeeded" && (x.nominated || x.selected)))) rtt = x.currentRoundTripTime;
        });
        send(jb, rtt);
      }).catch(function () { send(null, null); });
    }, 1000);
  };

  /** For the WebRTC-track fallback: just measure and report the delay. */
  DualPlayer.prototype.trackMode = function (pc) { this.packetMode = false; this.ch = null; this.watch(pc); };

  DualPlayer.prototype.stop = function () {
    this.ch = null;
    clearInterval(this.targetTimer);
    clearInterval(this.statsTimer);
    if (this.node) this.node.port.postMessage({ reset: true });
  };

  global.DualPlayer = DualPlayer;
})(this);
