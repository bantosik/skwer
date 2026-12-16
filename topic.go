package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var keyRe = regexp.MustCompile(`^[A-Za-z0-9._:/-]{1,128}$`)

// ---- wire format, described in docs/PROTOCOL.md ----

type inMsg struct {
	T      string          `json:"t"`
	N      uint64          `json:"n"`
	K      string          `json:"k"`
	P      json.RawMessage `json:"p"`
	Val    json.RawMessage `json:"val"`
	Ver    uint64          `json:"ver"`
	Life   string          `json:"life"`
	Type   string          `json:"type"`
	Data   json.RawMessage `json:"data"`
	To     string          `json:"to"`
	C      float64         `json:"c"`
	V      int             `json:"v"`
	Topic  string          `json:"topic"`
	Host   string          `json:"host"`
	Pub    string          `json:"pub"`
	Sig    string          `json:"sig"`
	Guest  string          `json:"guest"`
	Resume string          `json:"resume"`
	Since  uint64          `json:"since"`
}

type change struct {
	K   string          `json:"k"`
	V   json.RawMessage `json:"v,omitempty"`
	O   string          `json:"o,omitempty"`
	Ver uint64          `json:"ver"`
	At  int64           `json:"at"`
	Del bool            `json:"del,omitempty"`
}

type peer struct {
	ID     string `json:"id"`
	Player string `json:"player"`
}

type welcomeMsg struct {
	T       string   `json:"t"`
	You     string   `json:"you"`
	Player  string   `json:"player"`
	Resume  string   `json:"resume"`
	Resumed bool     `json:"resumed"`
	Full    bool     `json:"full"`
	Seq     uint64   `json:"seq"`
	Ack     uint64   `json:"ack"`
	Now     int64    `json:"now"`
	Tick    int64    `json:"tick"`
	Peers   []peer   `json:"peers"`
	State   []change `json:"state"`
}

type tickMsg struct {
	T   string   `json:"t"`
	Seq uint64   `json:"seq"`
	Ack uint64   `json:"ack"`
	Now int64    `json:"now"`
	Ch  []change `json:"ch"`
}

type resMsg struct {
	T   string  `json:"t"`
	N   uint64  `json:"n"`
	OK  bool    `json:"ok"`
	Err string  `json:"err,omitempty"`
	Cur *change `json:"cur,omitempty"`
}

type evMsg struct {
	T    string          `json:"t"`
	Type string          `json:"type"`
	Data json.RawMessage `json:"data,omitempty"`
	From string          `json:"from"`
}

type peerMsg struct {
	T      string `json:"t"` // join | leave
	ID     string `json:"id"`
	Player string `json:"player,omitempty"`
}

type pongMsg struct {
	T   string  `json:"t"`
	C   float64 `json:"c"`
	Now int64   `json:"now"`
}

type errMsg struct {
	T    string `json:"t"`
	Code string `json:"code"`
	Msg  string `json:"msg"`
}

func enc(v any) []byte {
	b, err := json.Marshal(v)
	if err != nil {
		panic(err) // only our own structs and already valid JSON get here
	}
	return b
}

// ---- one connected socket ----

type client struct {
	ws     *wsConn
	out    chan []byte
	queued atomic.Int32 // messages not yet handed to the kernel
	dead   atomic.Bool
}

func (c *client) push(b []byte) {
	if c.dead.Load() {
		return
	}
	c.queued.Add(1)
	select {
	case c.out <- b:
	default: // far behind on messages that cannot be merged: let it reconnect
		c.drop()
	}
}

func (c *client) drop() {
	if !c.dead.Swap(true) {
		c.ws.c.Close()
	}
}

func (c *client) writer(stop <-chan struct{}) {
	ping := time.NewTicker(5 * time.Second)
	defer ping.Stop()
	for {
		select {
		case b := <-c.out:
			if c.ws.writeText(b) != nil {
				c.drop()
				return
			}
			c.queued.Add(-1)
		case <-ping.C:
			if c.ws.ping() != nil {
				c.drop()
				return
			}
		case <-stop:
			return
		}
	}
}

// ---- world state ----

type entity struct {
	val    json.RawMessage
	fields map[string]json.RawMessage // set when val is an object
	owner  string
	sess   string // id of the creator if it dies with them
	ver    uint64
	at     int64
}

type session struct {
	id, player, resume string
	cl                 *client // nil while the connection is down
	gone               time.Time
	ack                uint64
	results            map[uint64][]byte
	dirty              map[string]struct{}
	tokens             float64
	refill             time.Time
}

// topic is an actor: everything below inbox is touched only by run().
type topic struct {
	hub   *hub
	hash  string
	inbox chan func()
	refs  int // open sockets, guarded by hub.mu

	seq      uint64
	ents     map[string]*entity
	tomb     map[string]change
	sessions map[string]*session
	unsaved  bool // the world has changes that are not on disk
	failed   bool // the last write failed, wait for nextSave before the next one
	nextSave time.Time
	saving   chan error // a write is running and will report here, nil if none
	closing  bool
}

type hub struct {
	cfg    Config
	mu     sync.Mutex
	topics map[string]*topic
	closed bool
	wg     sync.WaitGroup
	conns  atomic.Int64
	lost   atomic.Int64 // worlds that could not be written before the server stopped
}

func newHub(cfg Config) *hub { return &hub{cfg: cfg, topics: map[string]*topic{}} }

func topicHash(name string) string {
	s := sha256.Sum256([]byte(name))
	return hex.EncodeToString(s[:])
}

// get returns the running topic and holds a reference until release.
func (h *hub) get(name string) (*topic, string) {
	hash := topicHash(name)
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closed {
		return nil, "shutting_down"
	}
	t := h.topics[hash]
	if t == nil {
		if len(h.topics) >= h.cfg.MaxTopics {
			return nil, "server_full"
		}
		t = &topic{hub: h, hash: hash, inbox: make(chan func(), 256), ents: map[string]*entity{},
			tomb: map[string]change{}, sessions: map[string]*session{}}
		if err := t.load(); err != nil {
			log.Printf("topic %.8s: cannot load saved world: %v", hash, err)
			return nil, "storage"
		}
		h.topics[hash] = t
		h.wg.Add(1)
		go t.run()
	}
	t.refs++
	return t, ""
}

func (h *hub) release(t *topic) {
	h.mu.Lock()
	t.refs--
	h.mu.Unlock()
}

func (h *hub) shutdown() {
	h.mu.Lock()
	h.closed = true
	for _, t := range h.topics {
		select {
		case t.inbox <- t.closeAll:
		default:
			go func() { t.inbox <- t.closeAll }()
		}
	}
	h.mu.Unlock()
	h.wg.Wait()
}

func (t *topic) closeAll() {
	t.closing = true
	for id, s := range t.sessions {
		if s.cl != nil {
			s.cl.dead.Store(true)
			s.cl.ws.close(1012, "server restart")
		}
		t.leave(id)
	}
}

func (t *topic) run() {
	defer t.hub.wg.Done()
	tk := time.NewTicker(t.hub.cfg.Tick)
	defer tk.Stop()
	for {
		select {
		case f := <-t.inbox:
			f()
		case <-tk.C:
			t.tick()
			if len(t.sessions) == 0 && t.tryClose() {
				return
			}
		}
	}
}

// tryClose forgets the topic once it is empty and on disk. While the disk refuses, the world
// stays in memory and is tried again every --save, unless the server is stopping.
func (t *topic) tryClose() bool {
	if t.failed && !t.closing && time.Now().Before(t.nextSave) {
		return false
	}
	t.saveNow()
	if t.unsaved && !t.closing {
		return false
	}
	t.hub.mu.Lock()
	defer t.hub.mu.Unlock()
	if t.refs > 0 || len(t.inbox) > 0 {
		return false
	}
	if t.unsaved {
		t.hub.lost.Add(1)
	}
	delete(t.hub.topics, t.hash)
	return true
}

func nowMs() int64 { return time.Now().UnixMilli() }

func (e *entity) change(k string) change {
	return change{K: k, V: e.val, O: e.owner, Ver: e.ver, At: e.at}
}

func (t *topic) touch(k string, e *entity) {
	t.seq++
	e.ver, e.at = t.seq, nowMs()
	delete(t.tomb, k)
	t.mark(k, e.sess == "")
}

func (t *topic) mark(k string, persistent bool) {
	for _, s := range t.sessions {
		s.dirty[k] = struct{}{}
	}
	if persistent && !t.unsaved {
		t.unsaved = true
		t.nextSave = time.Now().Add(t.hub.cfg.Save)
	}
}

func (t *topic) remove(k string) {
	e := t.ents[k]
	if e == nil {
		return
	}
	delete(t.ents, k)
	t.seq++
	t.tomb[k] = change{K: k, Ver: t.seq, At: nowMs(), Del: true}
	t.mark(k, e.sess == "")
}

func (t *topic) tick() {
	now := time.Now()
	for id, s := range t.sessions {
		if s.cl == nil && now.Sub(s.gone) >= t.hub.cfg.Grace {
			t.leave(id)
		}
	}
	for _, s := range t.sessions {
		// A busy socket gets nothing now. Its dirty set keeps growing, and the next
		// tick it can take carries only the newest value of every changed key.
		if s.cl == nil || s.cl.queued.Load() > 0 || len(s.dirty) == 0 {
			continue
		}
		m := tickMsg{T: "tick", Seq: t.seq, Ack: s.ack, Now: nowMs(), Ch: make([]change, 0, len(s.dirty))}
		for k := range s.dirty {
			if e := t.ents[k]; e != nil {
				m.Ch = append(m.Ch, e.change(k))
			} else if d, ok := t.tomb[k]; ok {
				m.Ch = append(m.Ch, d)
			}
		}
		clear(s.dirty)
		s.cl.push(enc(m))
	}
	// Tombstones are needed by clients that are down but may still resume.
	cut := nowMs() - t.hub.cfg.Grace.Milliseconds() - 60_000
	for k, d := range t.tomb {
		if d.At < cut && !t.pendingAnywhere(k) {
			delete(t.tomb, k)
		}
	}
	if t.saving != nil {
		select {
		case err := <-t.saving:
			t.saved(err)
		default:
		}
	}
	if t.unsaved && now.After(t.nextSave) {
		t.saveAsync()
	}
}

func (t *topic) pendingAnywhere(k string) bool {
	for _, s := range t.sessions {
		if _, ok := s.dirty[k]; ok {
			return true
		}
	}
	return false
}

func (t *topic) broadcast(b []byte, except string) {
	for id, s := range t.sessions {
		if id != except && s.cl != nil {
			s.cl.push(b)
		}
	}
}

// attach joins a socket to the world, as a new session or as a returning one.
func (t *topic) attach(cl *client, player, resume string, since uint64) (*session, string) {
	if t.closing {
		return nil, "shutting_down"
	}
	var s *session
	if resume != "" {
		for _, x := range t.sessions {
			if x.resume == resume && x.player == player {
				s = x
			}
		}
	}
	w := welcomeMsg{T: "welcome", Tick: t.hub.cfg.Tick.Milliseconds(), Peers: []peer{}, State: []change{}}
	if s != nil {
		if s.cl != nil {
			s.cl.drop()
		}
		w.Resumed = true
	} else {
		if len(t.sessions) >= t.hub.cfg.MaxPeers {
			return nil, "topic_full"
		}
		s = &session{id: randHex(6), player: player, resume: randHex(16), results: map[uint64][]byte{},
			dirty: map[string]struct{}{}, tokens: float64(2 * t.hub.cfg.RateMsgs), refill: time.Now()}
		t.broadcast(enc(peerMsg{T: "join", ID: s.id, Player: player}), "")
		t.sessions[s.id] = s
		w.Full = true
	}
	s.cl = cl
	clear(s.dirty)
	for k, e := range t.ents {
		if w.Full || e.ver > since {
			w.State = append(w.State, e.change(k))
		}
	}
	if !w.Full {
		for _, d := range t.tomb {
			if d.Ver > since {
				w.State = append(w.State, d)
			}
		}
	}
	for id, x := range t.sessions {
		if id != s.id {
			w.Peers = append(w.Peers, peer{id, x.player})
		}
	}
	w.You, w.Player, w.Resume, w.Seq, w.Ack, w.Now = s.id, player, s.resume, t.seq, s.ack, nowMs()
	cl.push(enc(w))
	return s, ""
}

// detach is called when the socket is gone. clean means the client said goodbye.
func (t *topic) detach(s *session, cl *client, clean bool) {
	if s.cl != cl {
		return // already replaced by a newer connection
	}
	s.cl, s.gone = nil, time.Now()
	if clean {
		t.leave(s.id)
	}
}

func (t *topic) leave(id string) {
	if t.sessions[id] == nil {
		return
	}
	delete(t.sessions, id)
	for k, e := range t.ents {
		if e.sess == id {
			t.remove(k)
		} else if e.owner == id {
			e.owner = ""
			t.touch(k, e)
		}
	}
	t.broadcast(enc(peerMsg{T: "leave", ID: id}), "")
}

func (s *session) allow(rate int) bool {
	now := time.Now()
	s.tokens = min(float64(2*rate), s.tokens+now.Sub(s.refill).Seconds()*float64(rate))
	s.refill = now
	if s.tokens < 1 {
		return false
	}
	s.tokens--
	return true
}

func asObject(v json.RawMessage) map[string]json.RawMessage {
	v = bytes.TrimSpace(v)
	if len(v) == 0 || v[0] != '{' {
		return nil
	}
	m := map[string]json.RawMessage{}
	if json.Unmarshal(v, &m) != nil {
		return nil
	}
	return m
}

func (t *topic) handle(s *session, cl *client, m inMsg) {
	if s.cl != cl {
		return
	}
	switch m.T {
	case "ping":
		cl.push(enc(pongMsg{"pong", m.C, nowMs()}))
		return
	case "send":
		if !s.allow(t.hub.cfg.RateMsgs) || len(m.Data) > t.hub.cfg.MaxValue || m.Type == "" || len(m.Type) > 64 {
			return
		}
		b := enc(evMsg{"ev", m.Type, m.Data, s.id})
		if m.To == "" {
			t.broadcast(b, s.id)
		} else if to := t.sessions[m.To]; to != nil && to.cl != nil {
			to.cl.push(b)
		}
		return
	}
	if m.N <= s.ack { // repeated after a reconnect: never apply twice
		if r, ok := s.results[m.N]; ok {
			cl.push(r)
		}
		return
	}
	s.ack = m.N
	s.dirty[""] = struct{}{} // empty key carries only the ack, see tick()
	errCode := ""
	if !s.allow(t.hub.cfg.RateMsgs) {
		errCode = "rate"
	} else {
		errCode = t.apply(s, m)
	}
	if errCode != "" || m.T == "claim" || m.T == "cas" {
		r := resMsg{T: "res", N: m.N, OK: errCode == "", Err: errCode}
		if e := t.ents[m.K]; e != nil {
			c := e.change(m.K)
			r.Cur = &c
		}
		b := enc(r)
		s.results[m.N] = b
		for n := range s.results {
			if n+64 < m.N {
				delete(s.results, n)
			}
		}
		cl.push(b)
	}
}

func (t *topic) apply(s *session, m inMsg) string {
	if !keyRe.MatchString(m.K) {
		return "bad_key"
	}
	if strings.HasPrefix(m.K, "player/") && m.K != "player/"+s.id {
		return "reserved"
	}
	e := t.ents[m.K]
	if m.T == "release" {
		if e != nil && e.owner == s.id && m.K != "player/"+s.id {
			e.owner = ""
			t.touch(m.K, e)
		}
		return ""
	}
	// Checked before ownership: the client retries with the fresh value, and its function
	// often finds nothing left to do, for example when the thing exists already.
	if m.T == "cas" && (e == nil && m.Ver != 0 || e != nil && m.Ver != e.ver) {
		return "conflict"
	}
	if e != nil && e.owner != "" && e.owner != s.id {
		return "owned"
	}
	if m.T == "del" {
		t.remove(m.K)
		return ""
	}
	isNew := e == nil
	if isNew && len(t.ents) >= t.hub.cfg.MaxEntities {
		return "full"
	}
	if isNew {
		e = &entity{val: json.RawMessage("{}"), fields: map[string]json.RawMessage{}}
		if m.K == "player/"+s.id {
			e.owner, e.sess = s.id, s.id
		}
	}
	switch m.T {
	case "claim":
		if !isNew && e.owner == s.id {
			return ""
		}
		e.owner = s.id
	case "set", "cas":
		v := m.P
		if m.T == "cas" {
			v = m.Val
		}
		if len(v) == 0 {
			return "bad_value"
		}
		obj := asObject(v)
		if m.T == "set" && obj != nil && e.fields != nil {
			merged := make(map[string]json.RawMessage, len(e.fields)+len(obj))
			for k, x := range e.fields {
				merged[k] = x
			}
			for k, x := range obj {
				merged[k] = x
			}
			obj, v = merged, enc(merged)
		}
		if len(v) > t.hub.cfg.MaxValue {
			return "too_big"
		}
		e.val, e.fields = v, obj
		if m.Life == "session" && e.sess == "" {
			e.sess = s.id
			if !isNew {
				t.unsaved = true // it has to disappear from disk
			}
		}
	default:
		return "bad_message"
	}
	t.ents[m.K] = e
	t.touch(m.K, e)
	return ""
}

// ---- persistence: one JSON file per topic, replaced atomically ----

type savedWorld struct {
	V    int                        `json:"v"`
	Seq  uint64                     `json:"seq"`
	Ents map[string]json.RawMessage `json:"ents"`
}

func (t *topic) path() string { return filepath.Join(t.hub.cfg.Data, t.hash+".json") }

func (t *topic) load() error {
	if t.hub.cfg.Data == "" {
		return nil
	}
	b, err := os.ReadFile(t.path())
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	var w savedWorld
	if err := json.Unmarshal(b, &w); err != nil {
		return err
	}
	t.seq = w.Seq
	for k, v := range w.Ents {
		t.ents[k] = &entity{val: v, fields: asObject(v), ver: w.Seq, at: nowMs()}
	}
	return nil
}

func (t *topic) snapshot() []byte {
	w := savedWorld{V: 1, Seq: t.seq, Ents: map[string]json.RawMessage{}}
	for k, e := range t.ents {
		if e.sess == "" {
			w.Ents[k] = e.val
		}
	}
	return enc(w)
}

// saved takes the result of a finished write. Only a write that worked counts as saved.
func (t *topic) saved(err error) {
	t.saving = nil
	if err == nil {
		if t.failed {
			log.Printf("topic %.8s: saved again", t.hash)
		}
		t.failed = false
		return
	}
	log.Printf("topic %.8s: SAVE FAILED, world is only in memory: %v", t.hash, err)
	t.unsaved, t.failed = true, true
	t.nextSave = time.Now().Add(t.hub.cfg.Save)
}

func (t *topic) saveAsync() {
	if t.saving != nil {
		return // previous write still running, try next tick
	}
	t.unsaved = false
	if t.hub.cfg.Data == "" {
		return
	}
	b, done := t.snapshot(), make(chan error, 1)
	t.saving = done
	go func() { done <- t.write(b) }()
}

// saveNow returns when everything is written, or with unsaved still set if that failed.
func (t *topic) saveNow() {
	if t.saving != nil {
		t.saved(<-t.saving)
	}
	if !t.unsaved {
		return
	}
	t.unsaved = false
	if t.hub.cfg.Data != "" {
		t.saved(t.write(t.snapshot()))
	}
}

func (t *topic) write(b []byte) error {
	f, err := os.CreateTemp(t.hub.cfg.Data, ".tmp-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if _, err = f.Write(b); err == nil {
		err = f.Sync()
	}
	if e := f.Close(); err == nil {
		err = e
	}
	if err != nil {
		return err
	}
	return os.Rename(f.Name(), t.path())
}
