package main

// Minimal RFC 6455 server side: text messages, fragmentation, ping/pong, close.
// No extensions (no compression). Everything else in the server only uses wsConn.

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	opCont, opText, opBinary = 0x0, 0x1, 0x2
	opClose, opPing, opPong  = 0x8, 0x9, 0xA
)

// errCleanClose: the peer said goodbye with a close frame (tab closed, reload, leave()).
var errCleanClose = errors.New("closed by peer")

type wsConn struct {
	c       net.Conn
	br      *bufio.Reader
	max     int
	idle    time.Duration
	wmu     sync.Mutex
	closing bool
}

func headerHas(h http.Header, name, token string) bool {
	for _, v := range h.Values(name) {
		for _, p := range strings.Split(v, ",") {
			if strings.EqualFold(strings.TrimSpace(p), token) {
				return true
			}
		}
	}
	return false
}

func wsAccept(w http.ResponseWriter, r *http.Request, maxMsg int, idle time.Duration) (*wsConn, error) {
	key := r.Header.Get("Sec-WebSocket-Key")
	raw, err := base64.StdEncoding.DecodeString(key)
	if r.Method != http.MethodGet || !headerHas(r.Header, "Connection", "upgrade") ||
		!headerHas(r.Header, "Upgrade", "websocket") || err != nil || len(raw) != 16 {
		http.Error(w, "this endpoint speaks WebSocket, see /docs/PROTOCOL.md", http.StatusUpgradeRequired)
		return nil, errors.New("not a websocket request")
	}
	if r.Header.Get("Sec-WebSocket-Version") != "13" {
		w.Header().Set("Sec-WebSocket-Version", "13")
		http.Error(w, "unsupported websocket version", http.StatusUpgradeRequired)
		return nil, errors.New("bad websocket version")
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "cannot upgrade", http.StatusInternalServerError)
		return nil, errors.New("no hijacker")
	}
	c, rw, err := hj.Hijack()
	if err != nil {
		return nil, err
	}
	// A small kernel buffer makes a slow client visible early, so it gets fewer, fresher ticks.
	if tc, ok := c.(*net.TCPConn); ok {
		_ = tc.SetWriteBuffer(64 << 10)
		_ = tc.SetNoDelay(true)
	}
	sum := sha1.Sum([]byte(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	_ = c.SetDeadline(time.Now().Add(10 * time.Second))
	_, err = fmt.Fprintf(c, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n",
		base64.StdEncoding.EncodeToString(sum[:]))
	if err != nil {
		c.Close()
		return nil, err
	}
	_ = c.SetDeadline(time.Time{})
	return &wsConn{c: c, br: rw.Reader, max: maxMsg, idle: idle}, nil
}

func (w *wsConn) write(op byte, p []byte) error {
	w.wmu.Lock()
	defer w.wmu.Unlock()
	if w.closing {
		return net.ErrClosed
	}
	if op == opClose {
		w.closing = true
	}
	buf := make([]byte, 0, len(p)+10)
	buf = append(buf, 0x80|op)
	switch n := len(p); {
	case n < 126:
		buf = append(buf, byte(n))
	case n < 1<<16:
		buf = append(buf, 126)
		buf = binary.BigEndian.AppendUint16(buf, uint16(n))
	default:
		buf = append(buf, 127)
		buf = binary.BigEndian.AppendUint64(buf, uint64(n))
	}
	_ = w.c.SetWriteDeadline(time.Now().Add(10 * time.Second))
	_, err := w.c.Write(append(buf, p...))
	return err
}

func (w *wsConn) writeText(p []byte) error { return w.write(opText, p) }
func (w *wsConn) ping() error              { return w.write(opPing, nil) }

func (w *wsConn) close(code uint16, reason string) {
	_ = w.write(opClose, append(binary.BigEndian.AppendUint16(nil, code), reason...))
	w.c.Close()
}

func (w *wsConn) fail(code uint16, reason string) error {
	w.close(code, reason)
	return errors.New(reason)
}

// read returns the next whole text message. Control frames are answered here.
func (w *wsConn) read() ([]byte, error) {
	var msg []byte
	started := false
	for {
		_ = w.c.SetReadDeadline(time.Now().Add(w.idle))
		var h [2]byte
		if _, err := io.ReadFull(w.br, h[:]); err != nil {
			return nil, err
		}
		fin, op, n := h[0]&0x80 != 0, h[0]&0x0f, uint64(h[1]&0x7f)
		if h[0]&0x70 != 0 || h[1]&0x80 == 0 {
			return nil, w.fail(1002, "protocol error")
		}
		if op >= opClose && (!fin || n > 125) {
			return nil, w.fail(1002, "bad control frame")
		}
		switch n {
		case 126:
			var b [2]byte
			if _, err := io.ReadFull(w.br, b[:]); err != nil {
				return nil, err
			}
			n = uint64(binary.BigEndian.Uint16(b[:]))
		case 127:
			var b [8]byte
			if _, err := io.ReadFull(w.br, b[:]); err != nil {
				return nil, err
			}
			n = binary.BigEndian.Uint64(b[:])
		}
		if n > uint64(w.max) || uint64(len(msg))+n > uint64(w.max) {
			return nil, w.fail(1009, "message too big")
		}
		var mask [4]byte
		if _, err := io.ReadFull(w.br, mask[:]); err != nil {
			return nil, err
		}
		p := make([]byte, n)
		if _, err := io.ReadFull(w.br, p); err != nil {
			return nil, err
		}
		for i := range p {
			p[i] ^= mask[i&3]
		}
		switch op {
		case opPing:
			if err := w.write(opPong, p); err != nil {
				return nil, err
			}
			continue
		case opPong:
			continue
		case opClose:
			if len(p) > 2 {
				p = p[:2]
			}
			_ = w.write(opClose, p)
			w.c.Close()
			return nil, errCleanClose
		case opText:
			if started {
				return nil, w.fail(1002, "unexpected new message")
			}
			started = true
		case opCont:
			if !started {
				return nil, w.fail(1002, "unexpected continuation")
			}
		case opBinary:
			return nil, w.fail(1003, "text messages only")
		default:
			return nil, w.fail(1002, "unknown opcode")
		}
		msg = append(msg, p...)
		if fin {
			if !utf8.Valid(msg) {
				return nil, w.fail(1007, "invalid utf-8")
			}
			return msg, nil
		}
	}
}
