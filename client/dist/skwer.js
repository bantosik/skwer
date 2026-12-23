/** Skwer client. One file, no dependencies. Docs: docs/API.md */
const isObj = (v) => v !== null && typeof v === "object" && !Array.isArray(v);
const merge = (a, b) => (isObj(a) && isObj(b) ? { ...a, ...b } : b);
function same(a, b) {
    if (a === b)
        return true;
    if (Array.isArray(a))
        return Array.isArray(b) && a.length === b.length && a.every((x, i) => same(x, b[i]));
    if (!isObj(a) || !isObj(b))
        return false;
    const ka = Object.keys(a);
    return ka.length === Object.keys(b).length && ka.every((k) => Object.hasOwn(b, k) && same(a[k], b[k]));
}
function clone(v, what) {
    const s = JSON.stringify(v);
    if (s === undefined)
        throw new TypeError(`skwer: ${what} must be JSON, got ${typeof v}`);
    return JSON.parse(s);
}
const KEY = /^[A-Za-z0-9._:/-]{1,128}$/;
function checkKey(key) {
    if (typeof key !== "string" || !KEY.test(key))
        throw new TypeError(`skwer: bad key ${JSON.stringify(key)}, use 1-128 characters from A-Z a-z 0-9 . _ : / -`);
}
const glob = (p) => new RegExp("^" + p.split("*").map((s) => s.replace(/[.+?^${}()|[\]\\]/g, "\\$&")).join(".*") + "$");
const b64 = (b) => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
function randomText(chars) {
    const abc = "abcdefghjkmnpqrstuvwxyz23456789";
    return Array.from(crypto.getRandomValues(new Uint8Array(chars)), (b) => abc[b % abc.length]).join("");
}
/** Reads the topic from the page address (#name). If there is none, makes a secret one and puts it there. */
export function topicFromURL(prefix = "world") {
    const t = decodeURIComponent(location.hash.slice(1));
    if (t)
        return t;
    const made = `${prefix}-${randomText(16)}`;
    history.replaceState(null, "", "#" + made);
    return made;
}
/**
 * Turns what a person typed into a topic of this game: gameTopic("town", "Bartek's World") is "town/bartek-s-world".
 * Also takes a shared link, or a topic made here before. Without a name it makes a secret one.
 */
export function gameTopic(game, name) {
    if (!/^[A-Za-z0-9._-]{1,40}$/.test(game))
        throw new TypeError(`skwer: bad game name ${JSON.stringify(game)}, use 1-40 characters from A-Z a-z 0-9 . _ -`);
    if (name === undefined)
        return `${game}/${randomText(16)}`;
    let text = name.trim();
    const link = /^[^\s#]*\/[^\s#]*#(.+)$/.exec(text);
    if (link)
        try {
            text = decodeURIComponent(link[1]);
        }
        catch {
            text = link[1];
        }
    else if (/^\w+:\/\//.test(text))
        throw new TypeError("skwer: this link has no world after #");
    if (text.startsWith(game + "/"))
        text = text.slice(game.length + 1);
    const clean = text.normalize("NFKD").toLowerCase()
        .replace(/[\u0300-\u036f]/g, "").replace(/ł/g, "l") // ó is o, and ł has no decomposition
        // Letters of other alphabets become their code, so that two different names stay different.
        .replace(/[^\x00-\x7f]/gu, (c) => (/[\p{L}\p{N}\p{M}]/u.test(c) ? `_${c.codePointAt(0).toString(16)}` : "-"))
        .replace(/[^a-z0-9._]+/g, "-").replace(/^-+|-+$/g, "");
    if (!/[a-z0-9]/.test(clean))
        throw new TypeError("skwer: a world name needs at least one letter or digit");
    const topic = `${game}/${clean}`;
    if (topic.length > 128)
        throw new TypeError("skwer: this world name is too long");
    return topic;
}
let keyPair;
function idb(mode, run) {
    return new Promise((ok, no) => {
        const open = indexedDB.open("skwer", 1);
        open.onupgradeneeded = () => open.result.createObjectStore("keys");
        open.onerror = () => no(open.error);
        open.onsuccess = () => {
            const tx = open.result.transaction("keys", mode);
            const rq = run(tx.objectStore("keys"));
            tx.oncomplete = () => { ok(rq.result); open.result.close(); };
            tx.onerror = tx.onabort = () => { no(tx.error); open.result.close(); };
        };
    });
}
async function loadKeys() {
    const stored = typeof indexedDB !== "undefined";
    if (stored) {
        const k = await idb("readonly", (s) => s.get("me")).catch(() => undefined);
        if (k)
            return k;
    }
    const made = (await crypto.subtle.generateKey({ name: "Ed25519" }, false, ["sign", "verify"]));
    if (stored) {
        // Another tab may have been faster: add() fails then, and the stored pair wins.
        await idb("readwrite", (s) => s.add(made, "me")).catch(() => { });
        const k = await idb("readonly", (s) => s.get("me")).catch(() => undefined);
        if (k)
            return k;
    }
    return made;
}
const sign = async (text) => {
    const k = await (keyPair ??= loadKeys());
    const [pub, sig] = await Promise.all([
        crypto.subtle.exportKey("raw", k.publicKey),
        crypto.subtle.sign({ name: "Ed25519" }, k.privateKey, new TextEncoder().encode(text)),
    ]);
    return { pub: b64(pub), sig: b64(sig) };
};
let memoryGuest = "";
function guestSecret() {
    try {
        let g = localStorage.getItem("skwer-guest");
        if (!g)
            localStorage.setItem("skwer-guest", (g = randomText(32)));
        return g;
    }
    catch {
        return (memoryGuest ||= randomText(32));
    }
}
/** "p_" or "g_" and the first 12 bytes of a SHA-256, as the server makes player ids. */
async function playerId(prefix, b) {
    return prefix + b64(new Uint8Array(await crypto.subtle.digest("SHA-256", b)).slice(0, 12));
}
/** Seconds until a JWT's exp, or 0 if it has none that can be read. */
function ticketLife(t) {
    try {
        const p = JSON.parse(atob(t.split(".")[1].replace(/-/g, "+").replace(/_/g, "/")));
        return typeof p.exp === "number" ? p.exp - Date.now() / 1000 : 0;
    }
    catch {
        return 0;
    }
}
class Refused extends Error {
}
// ---- address ----
function parse(address) {
    const m = /^(?:(wss?|https?):\/\/)?([^/]+)\/(.+)$/.exec(address);
    if (!m)
        throw new TypeError('skwer: join needs an address "host/topic"'); // not repeated: the topic is a secret
    const [, scheme, hostPart, topic] = m;
    if (!/^[A-Za-z0-9._/-]{1,128}$/.test(topic))
        throw new TypeError("skwer: topic must be 1-128 characters from A-Z a-z 0-9 . _ / -");
    const name = hostPart.replace(/:\d+$/, "");
    const local = /^(localhost|127\.\d+\.\d+\.\d+|\[::1\]|10\.\d+\.\d+\.\d+|192\.168\.\d+\.\d+|172\.(1[6-9]|2\d|3[01])\.\d+\.\d+)$/.test(name);
    const secure = scheme ? scheme === "wss" || scheme === "https" : !local;
    const u = new URL(`${secure ? "https" : "http"}://${hostPart}/ws`);
    return { ws: (secure ? "wss://" : "ws://") + u.host + "/ws", host: u.host, topic };
}
// ---- world ----
class WorldImpl {
    opts;
    id = "";
    player = "";
    role = "";
    status = "connecting";
    topic;
    ready;
    me;
    shared;
    ws;
    url;
    host;
    base = new Map();
    ops = new Map();
    view = new Map();
    peerMap = new Map();
    queue = [];
    n = 0;
    seq = 0;
    resume = "";
    ticket = "";
    /** The ticket in the last hello was not new, so a refusal may only mean that the space's keys have changed. */
    ticketReused = false;
    ticketAgain = false;
    /** Server time minus ours in seconds, once the server said that our clock is wrong. */
    skew = 0;
    lastTrouble = "";
    tickMs = 66;
    offset = 0;
    bestRtt = Infinity;
    latest = 0;
    sentAt = new Map();
    timers = new Map();
    subs = [];
    mine;
    tries = 0;
    closed = false;
    /** When the unanswered ping was sent, 0 if there is none. */
    asked = 0;
    pinger;
    greeting;
    retry;
    readyOk;
    readyNo;
    constructor(address, opts) {
        this.opts = opts;
        const a = parse(address);
        this.url = a.ws;
        this.host = a.host;
        this.topic = a.topic;
        this.ready = new Promise((ok, no) => { this.readyOk = ok; this.readyNo = no; });
        this.ready.catch(() => { }); // the refusal is also printed, no unhandled rejection needed
        const self = this;
        this.me = {
            get key() { return self.id ? "player/" + self.id : ""; },
            get value() { return self.mine; },
            set(patch, opts) {
                if (!isObj(patch))
                    throw new TypeError("skwer: me.set needs an object");
                const p = clone(patch, "me.set value");
                self.mine = { ...self.mine, ...p };
                if (self.id)
                    self.localSet("player/" + self.id, p, undefined, opts?.hz);
            },
        };
        this.shared = {
            get: (key) => this.get(key)?.value,
            set: (key, value) => this.set(key, value),
        };
        if (typeof window !== "undefined")
            addEventListener("pagehide", this.flushAll);
        this.connect();
    }
    /** A page that is closing still sends the last values. */
    flushAll = () => { if (this.status === "live")
        for (const k of [...this.ops.keys()])
            this.seal(k); };
    get peers() { return [...this.peerMap.values()]; }
    now() { return (this.latest = Math.max(this.latest, performance.now() + this.offset)); }
    get(key) { return this.view.get(key); }
    list(pattern = "*") {
        const re = glob(pattern);
        return [...this.view.values()].filter((e) => re.test(e.key));
    }
    // ---- writing ----
    set(key, patch, opts = {}) {
        checkKey(key);
        this.localSet(key, clone(patch, "value"), opts.life === "session" ? "session" : undefined, opts.hz);
    }
    localSet(key, p, life, hz) {
        if (this.closed)
            return;
        const list = this.opsOf(key);
        const last = list[list.length - 1];
        const own = !!this.view.get(key)?.mine;
        if (last && last.n === 0 && last.life === life && !last.own === !own)
            last.p = merge(last.p, p);
        else {
            if (last && last.n === 0)
                this.seal(key);
            list.push({ n: 0, kind: "set", p, own, ...(life && { life }) });
        }
        this.refresh(key);
        if (this.timers.has(key))
            return;
        const wait = (this.sentAt.get(key) ?? 0) + (hz ? 1000 / hz : this.tickMs) - performance.now();
        if (wait <= 0)
            this.flush(key);
        else
            this.timers.set(key, setTimeout(() => this.flush(key), wait));
    }
    delete(key) {
        checkKey(key);
        if (this.closed)
            return;
        this.seal(key);
        const n = ++this.n, own = !!this.view.get(key)?.mine;
        this.opsOf(key).push({ n, kind: "del", own });
        this.enqueue({ n, key, msg: { t: "del", n, k: key }, sent: false, own });
        this.refresh(key);
    }
    claim(key) {
        checkKey(key);
        return this.request("claim", key, {}).then((r) => {
            if (!r.ok && r.err !== "owned" && r.err !== "rate")
                throw new Error(`skwer: claim ${key} rejected: ${r.err}`);
            return r.ok;
        });
    }
    release(key) {
        checkKey(key);
        if (this.closed)
            return;
        this.seal(key);
        const n = ++this.n;
        if (this.view.get(key)?.mine && key !== this.me.key)
            this.opsOf(key).push({ n, kind: "rel" });
        this.enqueue({ n, key, msg: { t: "release", n, k: key }, sent: false });
        this.refresh(key);
    }
    async update(key, fn) {
        checkKey(key);
        await this.ready;
        for (let i = 0; i < 50; i++) {
            this.seal(key);
            const b = this.base.get(key);
            const next = fn(b ? clone(b.v, "value") : undefined);
            if (next === undefined)
                return b?.v;
            const val = clone(next, "update result");
            const r = await this.request("cas", key, { ver: b?.ver ?? 0, val });
            if (r.ok)
                return val;
            if (r.err !== "conflict" && r.err !== "rate")
                throw new Error(`skwer: update ${key} rejected: ${r.err}`);
            if (i > 2 || r.err === "rate")
                await new Promise((ok) => setTimeout(ok, Math.random() * 20 * (i + 1)));
        }
        throw new Error(`skwer: update ${key} gave up after 50 conflicts`);
    }
    send(type, data = null, to) {
        if (this.status === "live")
            this.raw({ t: "send", type, data, ...(to && { to }) });
    }
    opsOf(key) {
        let l = this.ops.get(key);
        if (!l)
            this.ops.set(key, (l = []));
        return l;
    }
    request(kind, key, extra) {
        if (this.closed)
            return Promise.reject(new Error("skwer: already left"));
        this.seal(key);
        const n = ++this.n;
        return new Promise((resolve, reject) => this.enqueue({ n, key, msg: { t: kind, n, k: key, ...extra }, sent: false, req: { kind, resolve, reject } }));
    }
    /** Send the waiting change. While offline it keeps collecting instead. */
    flush(key) {
        this.timers.delete(key);
        if (this.status === "live")
            this.seal(key);
    }
    /** Give the waiting local change of this key a number and send it. */
    seal(key) {
        const timer = this.timers.get(key);
        if (timer !== undefined) {
            clearTimeout(timer);
            this.timers.delete(key);
        }
        const op = this.ops.get(key)?.find((o) => o.n === 0);
        if (!op)
            return;
        op.n = ++this.n;
        this.sentAt.set(key, performance.now());
        this.enqueue({ n: op.n, key, msg: { t: "set", n: op.n, k: key, p: op.p, ...(op.life && { life: op.life }) }, sent: false, own: op.own });
    }
    enqueue(i) {
        this.queue.push(i);
        if (this.status === "live") {
            i.sent = true;
            this.raw(i.msg);
        }
    }
    raw(m) {
        if (this.ws?.readyState === 1)
            this.ws.send(JSON.stringify(m));
    }
    // ---- reading ----
    /** Recompute what the game sees for a key: server state plus our unconfirmed changes. */
    refresh(key) {
        const b = this.base.get(key);
        let v = b?.v;
        let owner = b?.o ?? (key === "player/" + this.id ? this.id : null);
        const ops = this.ops.get(key);
        if (ops) {
            for (const o of ops)
                if (o.kind === "rel")
                    owner = null;
                else
                    v = o.kind === "del" ? undefined : merge(v, o.p);
            if (!ops.length)
                this.ops.delete(key);
        }
        const old = this.view.get(key);
        if (v === undefined) {
            if (old) {
                this.view.delete(key);
                this.sentAt.delete(key);
                this.emit("delete", key, old);
            }
            return;
        }
        const e = {
            key, value: v, owner, mine: owner !== null && owner === this.id,
            version: b?.ver ?? 0, at: ops?.length ? this.now() : b.at,
        };
        const changed = !old || old.owner !== owner || old.mine !== e.mine || !same(old.value, v);
        this.view.set(key, changed ? e : { ...e, value: old.value });
        if (changed)
            this.emit("change", key, e, old);
    }
    take(c) {
        const b = this.base.get(c.k);
        if (b && b.ver > c.ver)
            return;
        if (c.del)
            this.base.delete(c.k);
        else
            this.base.set(c.k, { v: c.v, o: c.o ?? null, ver: c.ver, at: c.at });
    }
    dropOps(pred, touched) {
        for (const [k, l] of this.ops) {
            const left = l.filter((o) => !pred(o, k));
            if (left.length !== l.length) {
                this.ops.set(k, left);
                touched.add(k);
            }
        }
    }
    // ---- events ----
    on(ev, a, b) {
        const filtered = ev === "change" || ev === "delete" || ev === "event";
        const cb = filtered ? b : a;
        if (typeof cb !== "function" || (filtered && typeof a !== "string"))
            throw new TypeError(filtered ? `skwer: on("${ev}", pattern, callback)` : `skwer: on("${ev}", callback)`);
        if (!filtered && !["join", "leave", "status", "reject"].includes(ev))
            throw new TypeError(`skwer: unknown event "${ev}"`);
        const s = { ev, cb, live: ev !== "change" && ev !== "join", ...(filtered && { re: glob(a) }) };
        this.subs.push(s);
        if (!s.live)
            queueMicrotask(() => {
                if (!this.subs.includes(s))
                    return;
                s.live = true;
                if (ev === "change") {
                    for (const e of [...this.view.values()])
                        if (s.re.test(e.key))
                            this.call(s, e);
                }
                else
                    for (const p of this.peers)
                        this.call(s, p);
            });
        return () => { this.subs = this.subs.filter((x) => x !== s); };
    }
    emit(ev, name, ...args) {
        let any = false;
        for (const s of this.subs)
            if (s.ev === ev && s.live && (!s.re || s.re.test(name))) {
                any = true;
                this.call(s, ...args);
            }
        return any;
    }
    call(s, ...args) {
        try {
            s.cb(...args);
        }
        catch (e) {
            console.error(`skwer: error in on("${s.ev}") callback`, e);
        }
    }
    setStatus(s) {
        if (this.status === s)
            return;
        this.status = s;
        this.emit("status", "", s);
    }
    // ---- connection ----
    connect() {
        const ws = (this.ws = new WebSocket(this.url));
        ws.onmessage = (m) => { if (ws === this.ws)
            this.receive(JSON.parse(m.data), ws); };
        ws.onclose = () => this.lost(ws);
        ws.onerror = () => { };
        // Some networks swallow a connection attempt without ever reporting a failure.
        clearTimeout(this.greeting);
        this.greeting = setTimeout(() => { if (this.status !== "live") {
            ws.close();
            this.lost(ws);
        } }, 5_000);
        clearInterval(this.pinger);
        this.asked = 0;
        let last = 0;
        this.pinger = setInterval(() => {
            const t = performance.now();
            // Counting from an unanswered ping keeps a throttled background tab from hanging up by mistake.
            if (this.asked && t - this.asked > 6_000) {
                ws.close();
                this.lost(ws);
            }
            else if (!this.asked && this.status === "live" && t - last > 2_400) {
                last = this.asked = t;
                this.raw({ t: "ping", c: t });
            }
        }, 800);
    }
    lost(ws) {
        if (ws !== this.ws)
            return;
        this.ws = undefined;
        clearInterval(this.pinger);
        clearTimeout(this.greeting);
        if (this.closed)
            return;
        this.setStatus("offline");
        const wait = Math.min(5000, 250 * 2 ** this.tries++) * (0.7 + Math.random() * 0.6);
        this.retry = setTimeout(() => this.connect(), wait);
    }
    async hello(nonce, ws) {
        const m = { t: "hello", v: 1, topic: this.topic, host: this.host };
        if (this.resume) {
            m.resume = this.resume;
            m.since = this.seq;
        }
        let signed = false;
        if (this.opts.identity !== "guest" && globalThis.crypto?.subtle) {
            try {
                Object.assign(m, await sign(`skwer-v1\n${nonce}\n${this.host}\n${this.topic}`));
                signed = true;
            }
            catch {
                keyPair = undefined;
            } // no Ed25519 here: continue as guest
        }
        if (!signed)
            m.guest = guestSecret();
        if (this.opts.access) {
            try {
                m.ticket = await this.getTicket(m);
            }
            catch (e) {
                if (ws !== this.ws)
                    return;
                if (e instanceof Refused)
                    return this.refused(e.message);
                const trouble = e instanceof Error ? e.message : String(e);
                if (trouble !== this.lastTrouble)
                    console.warn(`skwer: got no ticket, trying again: ${(this.lastTrouble = trouble)}`);
                ws.close(); // the server or the backend cannot be reached now: try again later
                return this.lost(ws);
            }
        }
        if (ws === this.ws)
            this.raw(m);
    }
    /** A ticket that is valid for at least another 30 seconds, from the cache, an invite or the game's backend. */
    async getTicket(hello) {
        this.ticketReused = !!this.ticket && ticketLife(this.ticket) > 30;
        if (this.ticketReused)
            return this.ticket;
        const a = this.opts.access;
        let t;
        if ("invite" in a) {
            const url = this.url.replace(/^ws/, "http").replace(/\/ws$/, "/tickets");
            // text/plain needs no CORS preflight; the server reads JSON either way
            const ask = async () => {
                let who = { guest: hello.guest };
                if (hello.pub) { // prove the key, so that nobody can spend an invite in someone else's name
                    const ts = Math.floor(Date.now() / 1000 + this.skew), code = a.invite.trim().toLowerCase();
                    const hash = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(code))), (b) => b.toString(16).padStart(2, "0")).join("");
                    who = { ...(await sign(`skwer-ticket-v1\n${this.host}\n${this.topic}\n${ts}\n${hash}`)), ts };
                }
                const r = await fetch(url, { method: "POST", headers: { "content-type": "text/plain" },
                    body: JSON.stringify({ invite: a.invite, topic: this.topic, ...who }) });
                return { r, b: await r.json().catch(() => ({})) };
            };
            let { r, b } = await ask();
            if (b.code === "clock" && typeof b.now === "number") { // our clock is wrong: sign again with the server's
                this.skew = b.now - Date.now() / 1000;
                ({ r, b } = await ask());
            }
            if (r.status === 408 || r.status === 429 || r.status >= 500)
                throw new Error(b.error ?? `${url} answered ${r.status}`);
            if (!r.ok)
                throw new Refused(b.code ? `${b.code}: ${b.error}` : `no_ticket: ${url} answered ${r.status}`);
            t = b.ticket;
        }
        else {
            const player = hello.pub
                ? await playerId("p_", Uint8Array.from(atob(hello.pub.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0)))
                : await playerId("g_", new TextEncoder().encode(hello.guest));
            t = await a.ticket({ topic: this.topic, host: this.host, player });
        }
        if (typeof t !== "string" || !t)
            throw new Refused("no_ticket: the ticket function gave no ticket");
        return (this.ticket = t);
    }
    refused(why) {
        this.closed = true;
        this.ws?.close(1000);
        this.setStatus("offline");
        console.error(`skwer: refused: ${why}`);
        this.fail(new Error(`skwer: ${why}`));
    }
    receive(m, ws) {
        const touched = new Set();
        switch (m.t) {
            case "challenge":
                void this.hello(m.nonce, ws);
                return;
            case "welcome":
                this.welcome(m);
                return;
            case "tick":
                this.seq = m.seq;
                for (const c of m.ch) {
                    this.take(c);
                    touched.add(c.k);
                }
                this.acked(m.ack, touched);
                break;
            case "res": {
                const i = this.queue.find((x) => x.n === m.n);
                this.queue = this.queue.filter((x) => x.n !== m.n);
                if (m.cur) {
                    this.take(m.cur);
                    touched.add(m.cur.k);
                }
                // The answer already reflects everything sent earlier for this key.
                if (i)
                    this.dropOps((o, k) => k === i.key && o.n !== 0 && o.n <= m.n, touched);
                for (const k of touched)
                    this.refresh(k);
                if (i?.req)
                    i.req.resolve(m);
                else if (i && !this.emit("reject", "", { key: i.key, reason: m.err }))
                    console.warn(`skwer: change of "${i.key}" rejected: ${m.err}`);
                return;
            }
            case "ev":
                this.emit("event", m.type, m.data, m.from);
                return;
            case "join": {
                const p = { id: m.id, player: m.player };
                this.peerMap.set(p.id, p);
                this.emit("join", "", p);
                return;
            }
            case "leave": {
                const p = this.peerMap.get(m.id);
                if (p) {
                    this.peerMap.delete(m.id);
                    this.emit("leave", "", p);
                }
                return;
            }
            case "pong":
                this.asked = 0;
                this.clock(m.now, performance.now() - m.c);
                return;
            case "err":
                if (["server_full", "topic_full", "player_full", "address_full", "shutting_down", "storage"].includes(m.code) && this.id)
                    return; // keep retrying
                // Clocks differ, or the key that signed our old ticket was replaced: get a fresh one once.
                if ((m.code === "ticket_expired" || m.code === "bad_ticket" && this.ticketReused) && this.opts.access && !this.ticketAgain) {
                    this.ticket = "";
                    this.ticketAgain = true;
                    return;
                }
                this.refused(`${m.code}: ${m.msg}`);
                return;
        }
        for (const k of touched)
            this.refresh(k);
    }
    acked(ack, touched) {
        this.queue = this.queue.filter((i) => i.n > ack || i.req);
        this.dropOps((o) => o.n !== 0 && o.n <= ack, touched);
    }
    /** Keep the clock estimate from the fastest round trip seen. */
    clock(server, rtt) {
        this.bestRtt *= 1.05; // slowly forget, computer clocks drift
        if (rtt > this.bestRtt)
            return;
        this.bestRtt = rtt;
        this.offset = server + rtt / 2 - performance.now();
    }
    welcome(m) {
        const touched = new Set();
        const oldKey = this.id ? "player/" + this.id : "";
        const first = !this.id;
        this.seq = m.seq;
        this.resume = m.resume;
        this.tickMs = m.tick;
        this.tries = 0;
        this.bestRtt = Infinity;
        if (first)
            this.offset = m.now - performance.now(); // a first guess, the ping below corrects it
        this.id = m.you;
        this.player = m.player;
        this.role = m.role ?? "play";
        this.ticketAgain = false;
        if (m.full) {
            for (const k of [...this.base.keys(), ...this.view.keys()])
                touched.add(k);
            this.base.clear();
        }
        for (const c of m.state) {
            this.take(c);
            touched.add(c.k);
        }
        if (m.resumed) {
            this.acked(m.ack, touched);
            for (const i of this.queue)
                i.sent = false; // the server ignores what it already has
        }
        else if (!first) {
            // The server forgot us: a new id, so nothing tied to the old one is valid any more.
            // That includes writes to things I owned: someone else may have moved them since.
            this.ops.delete(oldKey);
            this.dropOps((o) => !!o.own || o.kind === "rel", touched);
            const keep = [];
            for (const i of this.queue) {
                if (i.key === oldKey || i.own || i.msg.t === "release")
                    continue;
                if (i.req?.kind === "cas" && i.sent)
                    i.req.reject(new Error("skwer: connection lost, result unknown"));
                else
                    keep.push({ ...i, sent: false });
            }
            this.queue = keep;
        }
        const now = new Map(m.peers.map((p) => [p.id, p]));
        const before = new Map(this.peerMap);
        this.peerMap.clear();
        for (const [id, p] of now)
            this.peerMap.set(id, p);
        // Our own changes go out first and in order. Only then may callbacks run and add new ones.
        this.status = "live";
        for (const i of this.queue)
            if (!i.sent) {
                i.sent = true;
                this.raw(i.msg);
            }
        if (!m.resumed && this.mine) {
            const key = "player/" + this.id;
            this.opsOf(key).push({ n: 0, kind: "set", p: this.mine });
            touched.add(key);
        }
        for (const k of [...this.ops.keys()]) {
            touched.add(k);
            this.seal(k);
        }
        for (const k of touched)
            this.refresh(k);
        for (const [id, p] of before)
            if (!now.has(id))
                this.emit("leave", "", p);
        for (const [id, p] of now)
            if (!before.has(id))
                this.emit("join", "", p);
        this.raw({ t: "ping", c: performance.now() });
        this.emit("status", "", "live");
        this.readyOk();
    }
    fail(e) {
        this.readyNo(e);
        for (const i of this.queue)
            i.req?.reject(e);
        this.queue = [];
        for (const t of this.timers.values())
            clearTimeout(t);
        this.timers.clear();
    }
    leave() {
        if (this.closed)
            return;
        for (const k of [...this.ops.keys()])
            this.seal(k);
        this.closed = true;
        if (typeof window !== "undefined")
            removeEventListener("pagehide", this.flushAll);
        clearTimeout(this.retry);
        clearTimeout(this.greeting);
        clearInterval(this.pinger);
        this.ws?.close(1000);
        this.fail(new Error("skwer: left"));
        this.setStatus("offline");
    }
}
/** Join a shared world. Address: "host/topic", for example "localhost:8080/my-secret-topic". */
export function join(address, opts = {}) {
    return new WorldImpl(address, opts);
}
const buffers = new WeakMap();
/**
 * Value of an entity for drawing: numbers glide between updates instead of jumping.
 * My own entities are returned as they are. Call it once per frame.
 */
export function smooth(w, key, opts = {}) {
    let buf = buffers.get(w);
    if (!buf) {
        const b = (buf = new Map());
        buffers.set(w, b);
        w.on("change", "*", (e, prev) => {
            if (!isObj(e.value))
                return;
            // I let it go: it is already where I see it, so its past must not be replayed to me.
            if (prev?.mine && !e.mine) {
                b.set(e.key, [{ at: e.at, v: e.value }]);
                return;
            }
            let l = b.get(e.key);
            if (!l)
                b.set(e.key, (l = []));
            const last = l[l.length - 1];
            // After a pause start from where it stood, not from a slow glide across the pause.
            if (last && e.at - last.at > 250)
                l.push({ at: e.at - 80, v: last.v });
            if (last && e.at <= l[l.length - 1].at)
                l[l.length - 1] = { at: l[l.length - 1].at, v: e.value };
            else
                l.push({ at: e.at, v: e.value });
            if (l.length > 40)
                l.splice(0, l.length - 40);
        });
        w.on("delete", "*", (e) => { b.delete(e.key); });
    }
    const e = w.get(key);
    const l = buf.get(key);
    if (!e || e.mine || !l?.length || !isObj(e.value))
        return e?.value;
    const t = w.now() - (opts.delay ?? 200);
    let i = l.length - 1;
    while (i > 0 && l[i].at > t)
        i--;
    const a = l[i], z = l[i + 1];
    if (!z || a.at > t)
        return (z ? a.v : e.value);
    const f = (t - a.at) / (z.at - a.at);
    const angles = opts.angles ?? ["rot"];
    const out = { ...z.v };
    const gliding = (opts.fields ?? Object.keys(out)).filter((k) => typeof a.v[k] === "number" && typeof out[k] === "number");
    if (gliding.some((k) => !angles.includes(k) && Math.abs(out[k] - a.v[k]) > (opts.snap ?? Infinity)))
        return z.v;
    for (const k of gliding) {
        const p = a.v[k], q = out[k];
        let d = q - p;
        if (angles.includes(k))
            d = Math.atan2(Math.sin(d), Math.cos(d));
        out[k] = p + d * f;
    }
    return out;
}
