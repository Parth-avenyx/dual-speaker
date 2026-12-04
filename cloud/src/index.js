/*
 * Dual Speaker cloud relay (Cloudflare Worker + one Durable Object per room).
 *
 * The main phone ("host") connects by WebSocket and sends its sound packets;
 * the relay passes each one straight on to every listener in the room.
 * Listeners send back how far behind they play, which goes to the host.
 * Nothing is stored. A room is addressed by a hash of its code, so the
 * relay never sees the code itself.
 */

const MAX_LISTENERS = 12;

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const m = url.pathname.match(/^\/r\/([0-9a-f]{32})$/);
    if (!m) return new Response("Dual Speaker relay is running.\n", { headers: { "content-type": "text/plain" } });
    if ((req.headers.get("Upgrade") || "").toLowerCase() !== "websocket") {
      return new Response("Expected a WebSocket.", { status: 426 });
    }
    return env.ROOMS.get(env.ROOMS.idFromName(m[1])).fetch(req);
  },
};

export class Room {
  constructor(state) {
    this.state = state;
  }

  open(tag) {
    return this.state.getWebSockets(tag).filter((w) => w.readyState === 1);
  }

  async fetch(req) {
    const url = new URL(req.url);
    const role = url.searchParams.get("role") === "host" ? "host" : "listener";
    const id = (url.searchParams.get("id") || "").replace(/[^0-9a-zA-Z]/g, "").slice(0, 32) || crypto.randomUUID().slice(0, 8);
    if (role === "listener" && this.open("listener").length >= MAX_LISTENERS) {
      return new Response("Room is full.", { status: 429 });
    }
    const [client, server] = Object.values(new WebSocketPair());
    if (role === "host") {
      // a newer host connection replaces an older one (e.g. after the network changed)
      for (const ws of this.state.getWebSockets("host")) { try { ws.close(4000, "replaced"); } catch (e) {} }
    }
    this.state.acceptWebSocket(server, [role]);
    server.serializeAttachment({ role, id });
    this.announce();
    return new Response(null, { status: 101, webSocket: client });
  }

  webSocketMessage(ws, msg) {
    const me = ws.deserializeAttachment() || {};
    if (me.role === "host") {
      if (typeof msg !== "string") {
        for (const l of this.open("listener")) { try { l.send(msg); } catch (e) {} }
      } else if (msg.length < 200) {
        let m; try { m = JSON.parse(msg); } catch (e) { return; }
        if (m.t === "ping") ws.send(JSON.stringify({ t: "pong", at: m.at }));
      }
      return;
    }
    if (typeof msg !== "string" || msg.length > 200) return;
    let m; try { m = JSON.parse(msg); } catch (e) { return; }
    if (m.t === "ping") {
      ws.send(JSON.stringify({ t: "pong", at: m.at }));
    } else if (m.t === "delay" && typeof m.ms === "number") {
      const out = JSON.stringify({ t: "delay", id: me.id, ms: Math.round(m.ms) });
      for (const h of this.open("host")) { try { h.send(out); } catch (e) {} }
    }
  }

  webSocketClose(ws) { try { ws.close(); } catch (e) {} this.announce(ws); }
  webSocketError(ws) { this.announce(ws); }

  /** Tell the host who is listening, and the listeners whether the host is there. */
  announce(gone) {
    const hosts = this.open("host").filter((w) => w !== gone);
    const ls = this.open("listener").filter((w) => w !== gone);
    const ids = ls.map((w) => (w.deserializeAttachment() || {}).id);
    const toHost = JSON.stringify({ t: "listeners", ids });
    for (const h of hosts) { try { h.send(toHost); } catch (e) {} }
    const toL = JSON.stringify({ t: "host", up: hosts.length > 0 });
    for (const l of ls) { try { l.send(toL); } catch (e) {} }
  }
}
