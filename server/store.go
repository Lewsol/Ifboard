package main

import (
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/gorilla/websocket"
)

const (
	maxFile   = 16 << 20
	fileQuota = 50 << 20
)

var (
	objectID    = regexp.MustCompile("^[0-9a-f]{32}$")
	metaPattern = regexp.MustCompile("^[A-Za-z0-9+/=]+$")
)

type request struct {
	*http.Request
	room, dev, id, sub string
	body               []byte
	now                int64
}

type response struct {
	code    int
	body    any
	notice  string
	targets []string
}

func (s *relay) store(w http.ResponseWriter, r *http.Request, parts []string) error {
	q := request{Request: r, room: parts[0], dev: r.Header.Get("X-Ifb-Dev")}
	transfer := parts[1] == "x"
	if len(parts) > 4 || (!transfer && len(parts) > 3) || (len(parts) > 2 && !objectID.MatchString(parts[2])) {
		w.WriteHeader(400)
		return nil
	}
	if len(parts) > 2 {
		q.id = parts[2]
	}
	token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !ok || !roomID.MatchString(token) {
		w.WriteHeader(401)
		return nil
	}
	limit := int64(maxFile)
	if transfer {
		if !deviceID.MatchString(q.dev) {
			w.WriteHeader(400)
			return nil
		}
		if len(parts) == 4 {
			q.sub = parts[3]
			if q.sub != "p" && !chunkID.MatchString(q.sub) {
				w.WriteHeader(400)
				return nil
			}
		}
		limit = 4<<20 + 64
	}

	// 先收完有大小限制的请求体，避免慢上传占用数据库连接。
	if r.Method == "PUT" || r.Method == "POST" {
		if r.ContentLength > limit {
			w.WriteHeader(413)
			return nil
		}
		data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
		if _, tooBig := err.(*http.MaxBytesError); tooBig {
			w.WriteHeader(413)
			return nil
		}
		if err != nil || len(data) == 0 || (transfer && r.Method == "POST" && len(data) > 64<<10) {
			w.WriteHeader(400)
			return nil
		}
		q.body = data
	}

	tx, err := s.db.BeginTx(r.Context(), nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	// 首次访问绑定房间口令，后续操作必须匹配同一摘要。
	hash := sha256.Sum256([]byte(token))
	q.now = time.Now().UnixMilli()
	res, err := tx.Exec(`INSERT INTO rooms(room,hash,active) VALUES(?,?,?)
        ON CONFLICT(room) DO UPDATE SET active=excluded.active WHERE hash=excluded.hash`, q.room, hash[:], q.now)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n == 0 {
		w.WriteHeader(401)
		return nil
	}

	var out response
	if transfer {
		out, err = q.transfer(tx)
	} else {
		out, err = q.files(tx, w.Header())
	}
	if err != nil {
		return err
	}
	if err = tx.Commit(); err != nil {
		return err
	}

	// 提交后再通知，确保收到通知的设备能立即读到新版本。
	if out.notice != "" {
		s.mu.Lock()
		for dev, p := range s.rooms[q.room] {
			if (out.targets == nil && dev != q.dev) || slices.Contains(out.targets, dev) {
				p.send(websocket.TextMessage, []byte(out.notice))
			}
		}
		s.mu.Unlock()
	}

	switch b := out.body.(type) {
	case nil:
		w.WriteHeader(out.code)
	case []byte:
		w.Header().Set("Content-Type", "application/octet-stream")
		w.WriteHeader(out.code)
		w.Write(b)
	default:
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(out.code)
		json.NewEncoder(w).Encode(b)
	}
	return nil
}

func (q request) files(tx *sql.Tx, h http.Header) (response, error) {
	notice := "files"
	if q.id != "" && q.Header.Get("X-Ifb-Quiet") == "1" {
		notice = ""
	} else if q.Method == "PUT" && q.Header.Get("X-Ifb-Notice") == "pins" {
		notice = "pins"
	}

	if q.Method == "DELETE" {
		res, err := tx.Exec("DELETE FROM files WHERE room=? AND (id=? OR ?='')", q.room, q.id, q.id)
		if err != nil {
			return response{}, err
		}
		count, err := res.RowsAffected()
		if count == 0 && q.id != "" {
			notice = ""
		}
		return response{code: 204, notice: notice}, err
	}

	if q.id == "" {
		if q.Method != "GET" {
			return response{code: 405}, nil
		}
		rows, err := tx.Query("SELECT id,ver,ts,length(data),meta FROM files WHERE room=? ORDER BY id", q.room)
		if err != nil {
			return response{}, err
		}
		defer rows.Close()
		list := []map[string]any{}
		used := 0
		for rows.Next() {
			var id, meta string
			var ver, ts int64
			var size int
			if err := rows.Scan(&id, &ver, &ts, &size, &meta); err != nil {
				return response{}, err
			}
			list = append(list, map[string]any{"id": id, "ver": ver, "ts": ts, "size": size, "meta": meta})
			used += size
		}
		return response{code: 200, body: map[string]any{"files": list, "used": used, "quota": fileQuota}}, rows.Err()
	}

	var ver, ts int64
	var meta string
	err := tx.QueryRow("SELECT ver,ts,meta FROM files WHERE room=? AND id=?", q.room, q.id).Scan(&ver, &ts, &meta)
	if err != nil && err != sql.ErrNoRows {
		return response{}, err
	}
	etag := fmt.Sprintf("%q", strconv.FormatInt(ver, 10))

	switch q.Method {
	case "GET":
		if err == sql.ErrNoRows {
			return response{code: 404}, nil
		}
		h.Set("ETag", etag)
		h.Set("X-Ifb-Ts", strconv.FormatInt(ts, 10))
		h.Set("X-Ifb-Meta", meta)
		if q.Header.Get("If-None-Match") == etag {
			return response{code: 304}, nil
		}
		var data []byte
		err = tx.QueryRow("SELECT data FROM files WHERE room=? AND id=?", q.room, q.id).Scan(&data)
		return response{code: 200, body: data}, err
	case "PUT":
		meta = q.Header.Get("X-Ifb-Meta")
		if len(meta) > 4096 || !metaPattern.MatchString(meta) {
			return response{code: 400}, nil
		}
		if match := q.Header.Get("If-Match"); match != "" && match != etag {
			return response{code: 412, body: map[string]int64{"ver": ver}}, nil
		}

		var used int
		if err := tx.QueryRow("SELECT COALESCE(SUM(length(data)),0) FROM files WHERE room=? AND id<>?", q.room, q.id).Scan(&used); err != nil {
			return response{}, err
		}
		if used+len(q.body) > fileQuota {
			return response{code: 413}, nil
		}

		_, err = tx.Exec("INSERT OR REPLACE INTO files(room,id,ver,ts,meta,data) VALUES(?,?,?,?,?,?)", q.room, q.id, ver+1, q.now, meta, q.body)
		return response{code: 200, body: map[string]int64{"ver": ver + 1, "ts": q.now}, notice: notice}, err
	default:
		return response{code: 405}, nil
	}
}
