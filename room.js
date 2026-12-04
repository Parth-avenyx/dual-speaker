/*
 * Dual Speaker rooms: connect phones by a 6-digit code, anywhere, with no
 * server of our own and no single service to depend on.
 *
 * The phones find each other by sending small encrypted messages through
 * several independent free public services at once (four MQTT brokers and
 * the PeerJS server). Any one of them working is enough. The sound itself
 * then goes straight between the phones (WebRTC), or through a public relay
 * if the networks don't allow a direct link.
 */
(function (global) {
  "use strict";

  var MQTT_BROKERS = [
    "wss://broker.emqx.io:8084/mqtt",
    "wss://broker.hivemq.com:8884/mqtt",
    "wss://test.mosquitto.org:8081/mqtt",
    "wss://mqtt.eclipseprojects.io/mqtt"
  ];
  var PEERJS_SERVER = "wss://0.peerjs.com/peerjs";
  // Our own relay on Cloudflare (cloud/): the normal way the sound travels.
  // Phone-to-phone is the backup when it can't be reached.
  var CLOUD_URL = "/*CLOUD_URL*/";
  if (CLOUD_URL.indexOf("/*") === 0) CLOUD_URL = "";

  var ICE_SERVERS = [
    { urls: ["stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302"] },
    { urls: "stun:stun.cloudflare.com:3478" },
    { urls: ["turn:eu-0.turn.peerjs.com:3478", "turn:us-0.turn.peerjs.com:3478"], username: "peerjs", credential: "peerjsp" },
    { urls: ["turn:openrelay.metered.ca:80", "turn:openrelay.metered.ca:443", "turns:openrelay.metered.ca:443?transport=tcp"],
      username: "openrelayproject", credential: "openrelayproject" }
  ];

  // Tests can point at local servers: ?mqtt=ws://...,ws://...&pj=ws://...
  try {
    var q = new URLSearchParams(global.location.search);
    if (global.DUAL_TEST || q.get("mqtt")) {
      var t = global.DUAL_TEST || {};
      MQTT_BROKERS = (t.mqtt || q.get("mqtt") || "").split(",").filter(Boolean);
      PEERJS_SERVER = t.pj || q.get("pj") || "";
      CLOUD_URL = t.cloud || q.get("cloud") || "";
      ICE_SERVERS = [];
    }
  } catch (e) {}

  var enc = new TextEncoder(), dec = new TextDecoder();

  function rid(n) {
    var a = new Uint8Array(n || 8); crypto.getRandomValues(a);
    return Array.prototype.map.call(a, function (b) { return ("0" + b.toString(16)).slice(-2); }).join("");
  }
  function hex(buf) {
    return Array.prototype.map.call(new Uint8Array(buf), function (b) { return ("0" + b.toString(16)).slice(-2); }).join("");
  }
  function b64(u8) { var s = ""; for (var i = 0; i < u8.length; i++) s += String.fromCharCode(u8[i]); return btoa(s); }
  function unb64(s) { var b = atob(s), u = new Uint8Array(b.length); for (var i = 0; i < b.length; i++) u[i] = b.charCodeAt(i); return u; }

  // Stereo, high-quality Opus
  function hifi(sdp) {
    return sdp.replace(/a=fmtp:(\d+) (.*useinbandfec=1.*)/g, function (m, pt, params) {
      if (params.indexOf("stereo=1") >= 0) return m;
      return "a=fmtp:" + pt + " " + params + ";stereo=1;sprop-stereo=1;maxaveragebitrate=128000";
    });
  }

  // ---------------- room secrets (from the code) ----------------

  function roomKeys(code) {
    var topic = crypto.subtle.digest("SHA-256", enc.encode("dualspk|v2|topic|" + code)).then(function (h) { return hex(h).slice(0, 32); });
    var key = crypto.subtle.importKey("raw", enc.encode("dualspk|v2|" + code), "PBKDF2", false, ["deriveKey"])
      .then(function (base) {
        return crypto.subtle.deriveKey({ name: "PBKDF2", salt: enc.encode("dualspk-salt-v2"), iterations: 20000, hash: "SHA-256" },
          base, { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
      });
    return Promise.all([topic, key]).then(function (r) { return { topic: r[0], key: r[1] }; });
  }
  function seal(key, obj) {
    var iv = crypto.getRandomValues(new Uint8Array(12));
    return crypto.subtle.encrypt({ name: "AES-GCM", iv: iv }, key, enc.encode(JSON.stringify(obj)))
      .then(function (ct) { return b64(iv) + "." + b64(new Uint8Array(ct)); });
  }
  function open(key, s) {
    var p = String(s).split(".");
    if (p.length !== 2) return Promise.reject(new Error("bad"));
    return crypto.subtle.decrypt({ name: "AES-GCM", iv: unb64(p[0]) }, key, unb64(p[1]))
      .then(function (pt) { return JSON.parse(dec.decode(pt)); });
  }

  // ---------------- transport 1: MQTT over WebSocket (minimal 3.1.1 client) ----------------

  function Mqtt(url, onMsg, onUp) {
    this.url = url; this.onMsg = onMsg; this.onUp = onUp;
    this.subs = []; this.ws = null; this.up = false; this.closed = false; this.backoff = 1000;
    this.buf = new Uint8Array(0);
    this.connect();
  }
  function mqttLen(n) { var out = []; do { var d = n % 128; n = Math.floor(n / 128); if (n > 0) d |= 128; out.push(d); } while (n > 0); return out; }
  function mqttStr(s) { var b = enc.encode(s); return [b.length >> 8, b.length & 255].concat(Array.prototype.slice.call(b)); }
  function mqttPacket(type, body) { return new Uint8Array([type].concat(mqttLen(body.length), body)); }
  Mqtt.prototype.connect = function () {
    var self = this;
    if (self.closed) return;
    var ws;
    try { ws = new WebSocket(self.url, "mqtt"); } catch (e) { return self.retry(); }
    ws.binaryType = "arraybuffer";
    self.ws = ws; self.buf = new Uint8Array(0);
    ws.onopen = function () {
      var body = mqttStr("MQTT").concat([4, 2, 0, 60], mqttStr("dualspk_" + rid(6)));
      ws.send(mqttPacket(0x10, body));
    };
    ws.onmessage = function (ev) {
      var d = new Uint8Array(ev.data), b = new Uint8Array(self.buf.length + d.length);
      b.set(self.buf); b.set(d, self.buf.length); self.buf = b;
      self.parse();
    };
    ws.onclose = ws.onerror = function () {
      if (self.ws !== ws) return;
      self.ws = null; clearInterval(self.ping);
      if (self.up) { self.up = false; self.onUp(); }
      self.retry();
    };
  };
  Mqtt.prototype.retry = function () {
    var self = this;
    if (self.closed) return;
    clearTimeout(self.rt);
    self.rt = setTimeout(function () { self.connect(); }, self.backoff);
    self.backoff = Math.min(self.backoff * 2, 15000);
  };
  Mqtt.prototype.parse = function () {
    while (this.buf.length >= 2) {
      var mul = 1, len = 0, i = 1, byte;
      do { if (i >= this.buf.length) return; byte = this.buf[i++]; len += (byte & 127) * mul; mul *= 128; } while (byte & 128);
      if (this.buf.length < i + len) return;
      var type = this.buf[0], body = this.buf.subarray(i, i + len);
      this.buf = this.buf.slice(i + len);
      this.handle(type, body);
    }
  };
  Mqtt.prototype.handle = function (type, body) {
    var self = this, kind = type >> 4;
    if (kind === 2) {                           // CONNACK
      if (body[1] !== 0) { try { self.ws.close(); } catch (e) {} return; }
      self.up = true; self.backoff = 1000;
      self.subs.forEach(function (t) { self.sendSub(t); });
      self.ping = setInterval(function () { self.raw(new Uint8Array([0xC0, 0])); }, 25000);
      self.onUp();
    } else if (kind === 3) {                    // PUBLISH
      var tl = (body[0] << 8) | body[1], topic = dec.decode(body.subarray(2, 2 + tl)), p = 2 + tl;
      if ((type >> 1) & 3) p += 2;
      self.onMsg(topic, dec.decode(body.subarray(p)));
    }
  };
  Mqtt.prototype.raw = function (u8) { try { if (this.ws && this.ws.readyState === 1) this.ws.send(u8); } catch (e) {} };
  Mqtt.prototype.sendSub = function (topic) {
    var id = 1 + Math.floor(Math.random() * 60000);
    this.raw(mqttPacket(0x82, [id >> 8, id & 255].concat(mqttStr(topic), [0])));
  };
  Mqtt.prototype.subscribe = function (topic) { this.subs.push(topic); if (this.up) this.sendSub(topic); };
  Mqtt.prototype.publish = function (topic, text) {
    if (!this.up) return;
    this.raw(mqttPacket(0x30, mqttStr(topic).concat(Array.prototype.slice.call(enc.encode(text)))));
  };
  Mqtt.prototype.close = function () {
    this.closed = true; clearTimeout(this.rt); clearInterval(this.ping);
    if (this.ws) { try { this.raw(new Uint8Array([0xE0, 0])); this.ws.close(); } catch (e) {} }
    this.ws = null; this.up = false;
  };

  // ---------------- transport 2: the PeerJS server as a message relay ----------------

  function PjRelay(url, myId, onMsg, onUp) {
    this.url = url; this.myId = myId; this.onMsg = onMsg; this.onUp = onUp;
    this.ws = null; this.up = false; this.closed = false; this.backoff = 1000;
    this.connect();
  }
  PjRelay.prototype.connect = function () {
    var self = this;
    if (self.closed || !self.url) return;
    var ws;
    try {
      ws = new WebSocket(self.url + "?key=peerjs&id=" + encodeURIComponent(self.myId) + "&token=" + rid(6) + "&version=1.5.5");
    } catch (e) { return self.retry(); }
    self.ws = ws;
    ws.onmessage = function (ev) {
      var m; try { m = JSON.parse(ev.data); } catch (e) { return; }
      if (m.type === "OPEN") {
        self.up = true; self.backoff = 1000; self.onUp();
        self.hb = setInterval(function () { self.raw({ type: "HEARTBEAT" }); }, 5000);
      } else if (m.type === "ID-TAKEN") {
        try { ws.close(); } catch (e) {}        // a stale copy of us is still registered; try again later
      } else if (m.type === "CANDIDATE" && m.payload && m.payload.d) {
        self.onMsg(m.src, m.payload.d);
      }
    };
    ws.onclose = ws.onerror = function () {
      if (self.ws !== ws) return;
      self.ws = null; clearInterval(self.hb);
      if (self.up) { self.up = false; self.onUp(); }
      self.retry();
    };
  };
  PjRelay.prototype.retry = function () {
    var self = this;
    if (self.closed) return;
    clearTimeout(self.rt);
    self.rt = setTimeout(function () { self.connect(); }, self.backoff);
    self.backoff = Math.min(self.backoff * 2, 15000);
  };
  PjRelay.prototype.raw = function (o) { try { if (this.ws && this.ws.readyState === 1) this.ws.send(JSON.stringify(o)); } catch (e) {} };
  PjRelay.prototype.send = function (dst, text) { if (this.up) this.raw({ type: "CANDIDATE", dst: dst, payload: { d: text } }); };
  PjRelay.prototype.close = function () {
    this.closed = true; clearTimeout(this.rt); clearInterval(this.hb);
    if (this.ws) { try { this.ws.close(); } catch (e) {} }
    this.ws = null; this.up = false;
  };

  // ---------------- the cloud relay ----------------

  function CloudLink(url, onMsg, onUp) {
    this.url = url; this.onMsg = onMsg; this.onUp = onUp;
    this.ws = null; this.up = false; this.closed = false; this.backoff = 500; this.rtt = null;
    this.connect();
  }
  CloudLink.prototype.connect = function () {
    var self = this;
    if (self.closed) return;
    var ws;
    try { ws = new WebSocket(self.url); } catch (e) { return self.retry(); }
    ws.binaryType = "arraybuffer";
    self.ws = ws;
    ws.onopen = function () {
      self.up = true; self.backoff = 500; self.onUp(true);
      self.ping = setInterval(function () { self.send(JSON.stringify({ t: "ping", at: performance.now() })); }, 2000);
    };
    ws.onmessage = function (ev) {
      if (typeof ev.data === "string") {
        var m; try { m = JSON.parse(ev.data); } catch (e) { return; }
        if (m.t === "pong") {
          var r = (performance.now() - m.at) / 1000;
          self.rtt = self.rtt == null ? r : self.rtt * 0.7 + r * 0.3;
          return;
        }
        self.onMsg(m);
      } else self.onMsg(ev.data);
    };
    ws.onclose = ws.onerror = function () {
      if (self.ws !== ws) return;
      self.ws = null; clearInterval(self.ping);
      if (self.up) { self.up = false; self.onUp(false); }
      self.retry();
    };
  };
  CloudLink.prototype.retry = function () {
    var self = this;
    if (self.closed) return;
    clearTimeout(self.rt);
    self.rt = setTimeout(function () { self.connect(); }, self.backoff);
    self.backoff = Math.min(self.backoff * 2, 8000);
  };
  CloudLink.prototype.send = function (d) {
    try { if (this.ws && this.ws.readyState === 1 && this.ws.bufferedAmount < 65536) this.ws.send(d); } catch (e) {}
  };
  CloudLink.prototype.close = function () {
    this.closed = true; clearTimeout(this.rt); clearInterval(this.ping);
    if (this.ws) { try { this.ws.close(); } catch (e) {} }
    this.ws = null; this.up = false;
  };

  // Packets travel to the relay two at a time (fewer messages): [u16 length][packet]...
  function packBatch(list) {
    var total = 0, i;
    for (i = 0; i < list.length; i++) total += 2 + list[i].byteLength;
    var out = new Uint8Array(total), v = new DataView(out.buffer), p = 0;
    for (i = 0; i < list.length; i++) {
      v.setUint16(p, list[i].byteLength); p += 2;
      out.set(new Uint8Array(list[i]), p); p += list[i].byteLength;
    }
    return out.buffer;
  }
  function unpackBatch(buf, each) {
    var v = new DataView(buf), p = 0;
    while (p + 2 <= buf.byteLength) {
      var n = v.getUint16(p); p += 2;
      if (p + n > buf.byteLength) return;
      each(buf.slice(p, p + n)); p += n;
    }
  }

  // ---------------- signalling: every message goes out on every transport ----------------

  // to: "host" or a listener id
  function Signal(code, myId, isHost, onMessage, onUp) {
    var self = this;
    self.myId = myId; self.isHost = isHost; self.onMessage = onMessage; self.onUp = onUp;
    self.seen = {}; self.links = []; self.closed = false;
    self.ready = roomKeys(code).then(function (k) {
      if (self.closed) return;
      self.key = k.key; self.topic = "dualspk/v2/" + k.topic;
      self.hostPj = "dualspk2-" + k.topic.slice(0, 20);
      var mine = isHost ? self.topic + "/host" : self.topic + "/to/" + myId;
      var up = function () { self.onUp(self.upCount()); };
      MQTT_BROKERS.forEach(function (u) {
        var m = new Mqtt(u, function (t, text) { self.receive(text); }, up);
        m.subscribe(mine);
        self.links.push(m);
      });
      if (PEERJS_SERVER) {
        self.pj = new PjRelay(PEERJS_SERVER, isHost ? self.hostPj : "dualspk2-l-" + myId,
          function (src, text) { self.receive(text); }, up);
        self.links.push(self.pj);
      }
    });
  }
  Signal.prototype.upCount = function () { return this.links.filter(function (l) { return l.up; }).length; };
  Signal.prototype.send = function (to, msg) {
    var self = this;
    msg.from = self.myId; msg.mid = rid(6); msg.at = Date.now();
    return self.ready.then(function () {
      if (self.closed) return;
      return seal(self.key, msg).then(function (text) {
        var topic = to === "host" ? self.topic + "/host" : self.topic + "/to/" + to;
        self.links.forEach(function (l) {
          if (l instanceof Mqtt) l.publish(topic, text);
          else l.send(to === "host" ? self.hostPj : "dualspk2-l-" + to, text);
        });
      });
    });
  };
  Signal.prototype.receive = function (text) {
    var self = this;
    if (!self.key) return;
    open(self.key, text).then(function (m) {
      if (!m || !m.mid || self.seen[m.mid] || m.from === self.myId) return;
      if (Math.abs(Date.now() - (m.at || 0)) > 120000) return;   // old or replayed
      self.seen[m.mid] = Date.now();
      self.onMessage(m);
    }).catch(function () {});
    // forget old message ids now and then
    if (Math.random() < 0.02) {
      var now = Date.now();
      Object.keys(self.seen).forEach(function (k) { if (now - self.seen[k] > 180000) delete self.seen[k]; });
    }
  };
  Signal.prototype.close = function () {
    this.closed = true;
    this.links.forEach(function (l) { l.close(); });
    this.links = [];
  };

  function newPc() {
    return new RTCPeerConnection({ iceServers: ICE_SERVERS, bundlePolicy: "max-bundle" });
  }

  // ---------------- host ----------------

  /**
   * opts.onState(upCount)   how many of the message services are reachable
   * opts.onListeners(list)  [{id, delay}]
   * opts.packets            true: send sound as our own packets (see send());
   *                         false: as a normal WebRTC audio track
   */
  function host(code, stream, opts) {
    var listeners = {};
    var sig, cloud = null, cloudListeners = {}, batch = [], sigUp = 0;
    function report() {
      var list = Object.keys(listeners).filter(function (k) { return listeners[k].connected; })
        .map(function (k) { return { id: k, delay: listeners[k].delay || 0 }; });
      Object.keys(cloudListeners).forEach(function (k) { list.push({ id: "c" + k, delay: cloudListeners[k].delay || 0 }); });
      opts.onListeners && opts.onListeners(list);
    }
    function stateChanged() { opts.onState && opts.onState(sigUp + (cloud && cloud.up ? 1 : 0)); }
    if (CLOUD_URL) {
      roomKeys(code).then(function (k) {
        if (!sig) return;
        cloud = new CloudLink(CLOUD_URL + "/r/" + k.topic + "?role=host", function (m) {
          if (!m || typeof m !== "object" || m instanceof ArrayBuffer) return;
          if (m.t === "listeners") {
            var next = {};
            (m.ids || []).forEach(function (id) { next[id] = cloudListeners[id] || { delay: 0 }; });
            cloudListeners = next;
            report();
          } else if (m.t === "delay" && cloudListeners[m.id] && m.ms > 0 && m.ms < 3000) {
            cloudListeners[m.id].delay = m.ms;
            report();
          }
        }, function (up) {
          if (!up) { cloudListeners = {}; report(); }
          stateChanged();
        });
      });
    }
    function drop(id, L) {
      if (listeners[id] !== L) return;
      try { L.pc.close(); } catch (e) {}
      delete listeners[id];
      report();
    }
    function offer(id) {
      var old = listeners[id];
      if (old) { try { old.pc.close(); } catch (e) {} }
      var pc = newPc(), s = rid(4);
      var L = { pc: pc, s: s, connected: false, delay: 0, pending: [], created: Date.now() };
      listeners[id] = L;
      if (opts.packets) {
        // unordered and never resent: a late packet is useless, and must not hold up the next ones
        L.audio = pc.createDataChannel("audio", { ordered: false, maxRetransmits: 0 });
        L.audio.binaryType = "arraybuffer";
      } else {
        stream.getTracks().forEach(function (t) { pc.addTrack(t, stream); });
      }
      var dc = pc.createDataChannel("ctl");
      dc.onmessage = function (ev) {
        try {
          var m = JSON.parse(ev.data);
          if (typeof m.delay === "number" && m.delay > 0 && m.delay < 3000) { L.delay = Math.round(m.delay); report(); }
        } catch (e) {}
      };
      dc.onclose = function () { drop(id, L); };
      pc.onicecandidate = function (e) { if (e.candidate) sig.send(id, { t: "ice", s: s, c: e.candidate.toJSON() }); };
      pc.onconnectionstatechange = function () {
        var st = pc.connectionState;
        if (st === "connected") { L.connected = true; report(); }
        else if (st === "failed" || st === "closed") drop(id, L);
        else if (st === "disconnected") {
          setTimeout(function () { if (pc.connectionState === "disconnected") drop(id, L); }, 8000);
        }
      };
      pc.createOffer().then(function (o) {
        o = { type: o.type, sdp: hifi(o.sdp) };
        return pc.setLocalDescription(o).then(function () { sig.send(id, { t: "offer", s: s, sdp: o.sdp }); });
      }).catch(function () { drop(id, L); });
    }
    sig = new Signal(code, "host", true, function (m) {
      var L = listeners[m.from];
      if (m.t === "hello") {
        // a new listener, or one that lost us: (re)connect unless already fine
        var age = L ? Date.now() - L.created : 0;
        if (!L || (!L.connected && age > 12000) || (m.fresh && age > 2000)) offer(m.from);
      } else if (m.t === "answer" && L && m.s === L.s && !L.answered) {
        L.answered = true;
        L.pc.setRemoteDescription({ type: "answer", sdp: hifi(m.sdp) }).then(function () {
          L.pending.forEach(function (c) { L.pc.addIceCandidate(c).catch(function () {}); });
          L.pending = [];
        }).catch(function () {});
      } else if (m.t === "ice" && L && m.s === L.s) {
        if (L.answered && L.pc.remoteDescription) L.pc.addIceCandidate(m.c).catch(function () {});
        else L.pending.push(m.c);
      } else if (m.t === "bye" && L) {
        drop(m.from, L);
      }
    }, function (up) { sigUp = up; stateChanged(); });
    return {
      /** Send one sound packet to every listener (skipped for a listener whose link is backed up). */
      send: function (buf) {
        if (cloud && cloud.up && Object.keys(cloudListeners).length) {
          batch.push(buf);
          if (batch.length >= 2) { cloud.send(packBatch(batch)); batch = []; }
        } else batch = [];
        for (var k in listeners) {
          var a = listeners[k].audio;
          if (a && a.readyState === "open" && a.bufferedAmount < 16384) { try { a.send(buf); } catch (e) {} }
        }
      },
      stop: function () {
        Object.keys(listeners).forEach(function (k) { try { listeners[k].pc.close(); } catch (e) {} });
        listeners = {};
        sig.close();
        if (cloud) cloud.close();
        sig = null;
      }
    };
  }

  // ---------------- listener ----------------

  /**
   * opts.onState(state, upCount)  "connecting" | "no-host" | "offline" | "connected" | "lost"
   * opts.onStream(stream, pc)        sound as a WebRTC track
   * opts.onPackets(channel, pc)      sound as our own packets on a data channel
   */
  function join(code, opts) {
    var myId = rid(8), sig, pc = null, cur = null, pending = [], dc = null, helloTimer = null, left = false;
    var sentHello = 0, up = 0, connected = false, first = true;
    var cloud = null, cloudPlaying = false, cloudCh = { onmessage: null, label: "audio" }, p2pOn = !CLOUD_URL, fallbackTimer = null;

    function state(s) { opts.onState && opts.onState(s, up); }
    function hello() {
      if (left || connected || !p2pOn) return;
      sig.send("host", { t: "hello", fresh: first });
      first = false;
      sentHello++;
      if (up === 0) state("offline");
      else if (sentHello > 3 && !pc) state("no-host");
    }
    function startHello() {
      if (!p2pOn) return;
      clearInterval(helloTimer);
      sentHello = 0;
      hello();
      helloTimer = setInterval(hello, 2500);
    }
    function closePc() { if (pc) { try { pc.close(); } catch (e) {} } pc = null; dc = null; cur = null; pending = []; }
    function lost() {
      if (left) return;
      connected = false;
      closePc();
      state("lost");
      first = true;
      startHello();
    }
    // Use phone-to-phone only if the cloud relay isn't delivering sound.
    function fallbackSoon() {
      clearTimeout(fallbackTimer);
      fallbackTimer = setTimeout(function () {
        if (left || cloudPlaying || p2pOn) return;
        p2pOn = true;
        startHello();
      }, 6000);
    }

    sig = new Signal(code, myId, false, function (m) {
      if (left) return;
      if (m.t === "offer" && cloudPlaying) return;
      if (m.t === "offer") {
        closePc();
        cur = m.s;
        pc = newPc();
        var my = pc;
        state("connecting");
        pc.ontrack = function (e) {
          var st = e.streams && e.streams[0] ? e.streams[0] : new MediaStream([e.track]);
          opts.onStream && opts.onStream(st, my);
        };
        pc.ondatachannel = function (e) {
          if (e.channel.label === "audio") {
            e.channel.binaryType = "arraybuffer";
            opts.onPackets && opts.onPackets(e.channel, my);
          } else dc = e.channel;
        };
        pc.onicecandidate = function (e) { if (e.candidate && my === pc) sig.send("host", { t: "ice", s: cur, c: e.candidate.toJSON() }); };
        pc.onconnectionstatechange = function () {
          if (my !== pc) return;
          var st = pc.connectionState;
          if (st === "connected") { connected = true; clearInterval(helloTimer); state("connected"); }
          else if (st === "failed" || st === "closed") lost();
          else if (st === "disconnected") setTimeout(function () { if (my === pc && pc.connectionState === "disconnected") lost(); }, 6000);
        };
        pc.setRemoteDescription({ type: "offer", sdp: m.sdp })
          .then(function () { return pc.createAnswer(); })
          .then(function (a) {
            a = { type: a.type, sdp: hifi(a.sdp) };
            return pc.setLocalDescription(a).then(function () {
              sig.send("host", { t: "answer", s: cur, sdp: a.sdp });
              pending.forEach(function (c) { pc.addIceCandidate(c).catch(function () {}); });
              pending = [];
            });
          }).catch(function () { lost(); });
      } else if (m.t === "ice" && pc && m.s === cur) {
        if (pc.remoteDescription) pc.addIceCandidate(m.c).catch(function () {});
        else pending.push(m.c);
      }
    }, function (n) {
      up = n;
      if (!connected && p2pOn) state(n === 0 ? "offline" : (pc ? "connecting" : "searching"));
    });
    startHello();

    if (CLOUD_URL) {
      state("searching");
      fallbackSoon();
      roomKeys(code).then(function (k) {
        if (left) return;
        cloud = new CloudLink(CLOUD_URL + "/r/" + k.topic + "?role=listener&id=" + myId, function (m) {
          if (left) return;
          if (m instanceof ArrayBuffer) {
            if (pc && connected) return;                     // already playing phone-to-phone
            if (!cloudPlaying) {
              cloudPlaying = true; connected = true;
              clearTimeout(fallbackTimer); clearInterval(helloTimer);
              state("connected");
              opts.onPackets && opts.onPackets(cloudCh, null);
            }
            unpackBatch(m, function (pkt) { if (cloudCh.onmessage) cloudCh.onmessage({ data: pkt }); });
          } else if (m.t === "host" && !m.up && !pc) {
            if (cloudPlaying) { cloudPlaying = false; connected = false; state("lost"); }
            state("no-host");
          }
        }, function (isUp) {
          if (isUp) { if (!connected) state("searching"); return; }
          if (cloudPlaying) { cloudPlaying = false; connected = false; state("lost"); }
          fallbackSoon();
        });
      });
    }

    return {
      sendDelay: function (ms) {
        if (cloudPlaying && cloud) { cloud.send(JSON.stringify({ t: "delay", ms: ms })); return; }
        try { if (dc && dc.readyState === "open") dc.send(JSON.stringify({ delay: ms })); } catch (e) {}
      },
      /** Round trip to the cloud relay (s), or null when not playing through it. */
      cloudRtt: function () { return cloudPlaying && cloud ? cloud.rtt : null; },
      leave: function () {
        left = true;
        clearInterval(helloTimer);
        clearTimeout(fallbackTimer);
        if (cloud) cloud.close();
        var s = sig;
        s.send("host", { t: "bye" }).then(function () { setTimeout(function () { s.close(); }, 800); }, function () { s.close(); });
        closePc();
      }
    };
  }

  global.DualRoom = { host: host, join: join, hifi: hifi };
})(this);
