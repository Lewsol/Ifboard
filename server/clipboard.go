package main

import (
	"io"
	"net/http"
	"time"

	"github.com/gorilla/websocket"
)

const (
	keep       = 30 * time.Minute
	maxMessage = 1 << 20
	maxPeers   = 16
)

type frame struct {
	kind int
	data []byte
}

type peer struct {
	ws   *websocket.Conn
	out  chan frame
	done chan struct{}
}

// 每条连接只有一个写协程。慢设备积压时断开，避免阻塞整个房间。
func (p *peer) send(kind int, data []byte) {
	select {
	case p.out <- frame{kind, data}:
	default:
		p.ws.Close()
	}
}

func (p *peer) writeLoop() {
	defer p.ws.Close()
	for {
		select {
		case f := <-p.out:
			p.ws.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if p.ws.WriteMessage(f.kind, f.data) != nil {
				return
			}
		case <-p.done:
			return
		}
	}
}

// 调用方持有房间锁，确保补发结束前不会插入实时消息。
func (s *relay) replay(room, dev string, p *peer) error {
	rows, err := s.db.Query(`SELECT data FROM last WHERE room=? AND dev<>? AND ts>=?
        ORDER BY ts`, room, dev, time.Now().Add(-keep).UnixMilli())
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var b []byte
		if err := rows.Scan(&b); err != nil {
			return err
		}
		p.send(websocket.BinaryMessage, b)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	p.send(websocket.TextMessage, []byte("replayed"))
	return nil
}

func (s *relay) connect(w http.ResponseWriter, r *http.Request, room string) {
	if !websocket.IsWebSocketUpgrade(r) {
		w.WriteHeader(426)
		return
	}
	dev := r.URL.Query().Get("dev")
	if !deviceID.MatchString(dev) {
		w.WriteHeader(400)
		return
	}

	s.mu.Lock()
	peers := s.rooms[room]
	if len(peers) >= maxPeers && peers[dev] == nil {
		s.mu.Unlock()
		w.WriteHeader(429)
		return
	}

	upgrader := websocket.Upgrader{HandshakeTimeout: 5 * time.Second}
	ws, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		s.mu.Unlock()
		return
	}
	defer ws.Close()
	if peers == nil {
		peers = make(map[string]*peer)
		s.rooms[room] = peers
	}
	if old := peers[dev]; old != nil {
		old.ws.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(4000, "replaced"), time.Now().Add(time.Second))
		old.ws.Close()
	}

	p := &peer{ws, make(chan frame, 2*maxPeers), make(chan struct{})}
	peers[dev] = p
	go p.writeLoop()
	defer func() {
		close(p.done)
		s.mu.Lock()
		defer s.mu.Unlock()
		if peers[dev] == p {
			delete(peers, dev)
			if len(peers) == 0 {
				delete(s.rooms, room)
			}
		}
	}()
	err = s.replay(room, dev, p)
	s.mu.Unlock()
	if err != nil {
		return
	}

	for {
		ws.SetReadDeadline(time.Now().Add(4 * time.Minute))
		kind, reader, err := ws.NextReader()
		if err != nil {
			return
		}
		b, err := io.ReadAll(io.LimitReader(reader, maxMessage+1))
		if err != nil {
			return
		}
		if len(b) > maxMessage || (kind == websocket.BinaryMessage && len(b) == 0) {
			// 给对端留时间接收关闭码，避免带未读数据直接断开。
			ws.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(1009, "invalid size"), time.Now().Add(time.Second))
			ws.SetReadDeadline(time.Now().Add(time.Second))
			ws.NextReader()
			return
		}

		s.mu.Lock()
		if peers[dev] != p {
			s.mu.Unlock()
			return
		}
		if kind == websocket.BinaryMessage {
			_, err = s.db.Exec("INSERT OR REPLACE INTO last(room,dev,ts,data) VALUES(?,?,?,?)", room, dev, time.Now().UnixMilli(), b)
			if err == nil {
				for id, other := range peers {
					if id != dev {
						other.send(kind, b)
					}
				}
			}
		} else {
			switch string(b) {
			case "ping":
				p.send(kind, []byte("pong"))
			case "sync":
				err = s.replay(room, dev, p)
			}
		}
		s.mu.Unlock()
		if err != nil {
			return
		}
	}
}
