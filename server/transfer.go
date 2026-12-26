package main

import (
	"database/sql"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
)

const (
	transferQuota = 300 << 20
	maxChunks     = 25
	day           = int64(24 * time.Hour / time.Millisecond)
)

var chunkID = regexp.MustCompile("^[0-9]{1,2}$")

func (q request) transfer(tx *sql.Tx) (response, error) {
	if _, err := tx.Exec("DELETE FROM transfers WHERE room=? AND expires<?", q.room, q.now); err != nil {
		return response{}, err
	}
	if q.id == "" {
		if q.Method != "GET" {
			return response{code: 405}, nil
		}
		rows, err := tx.Query(`SELECT t.id,finished,targets,acked,count(*),sum(length(data))
            FROM transfers t JOIN parts USING(room,id)
            WHERE room=? GROUP BY t.id ORDER BY finished`, q.room)
		if err != nil {
			return response{}, err
		}
		defer rows.Close()
		list := []map[string]any{}
		used := 0
		for rows.Next() {
			var id, targets, acked string
			var ts int64
			var count, size int
			if err := rows.Scan(&id, &ts, &targets, &acked, &count, &size); err != nil {
				return response{}, err
			}
			used += size
			if slices.Contains(strings.Split(targets, ","), q.dev) && !slices.Contains(strings.Split(acked, ","), q.dev) {
				list = append(list, map[string]any{"xid": id, "ts": ts, "chunks": count, "size": size})
			}
		}
		return response{code: 200, body: map[string]any{"xfers": list, "used": used, "quota": transferQuota}}, rows.Err()
	}

	var sender, to, acked string
	var finished int64
	err := tx.QueryRow("SELECT sender,finished,targets,acked FROM transfers WHERE room=? AND id=?", q.room, q.id).Scan(&sender, &finished, &to, &acked)
	if err != nil && err != sql.ErrNoRows {
		return response{}, err
	}
	if q.Method == "PUT" && q.sub != "" && q.sub != "p" {
		n, _ := strconv.Atoi(q.sub)
		if n >= maxChunks {
			return response{code: 413}, nil
		}
		if sender != "" && sender != q.dev {
			return response{code: 403}, nil
		}
		if finished != 0 {
			return response{code: 409}, nil
		}

		// 允许原块重传，配额只计算替换后的大小。
		var used int
		err = tx.QueryRow("SELECT COALESCE(sum(length(data)),0) FROM parts WHERE room=? AND NOT(id=? AND n=?)", q.room, q.id, n).Scan(&used)
		if err != nil {
			return response{}, err
		}
		if used+len(q.body) > transferQuota {
			return response{code: 413}, nil
		}
		if sender == "" {
			_, err = tx.Exec("INSERT INTO transfers(room,id,sender,expires) VALUES(?,?,?,?)", q.room, q.id, q.dev, q.now+day)
			if err != nil {
				return response{}, err
			}
		}
		_, err = tx.Exec("INSERT OR REPLACE INTO parts(room,id,n,data) VALUES(?,?,?,?)", q.room, q.id, n, q.body)
		return response{code: 204}, err
	}

	if err == sql.ErrNoRows {
		return response{code: 404}, nil
	}
	if q.sub == "p" || (q.Method == "POST" && q.sub == "") {
		if q.sub == "p" && q.Method != "GET" {
			return response{code: 405}, nil
		}
		if sender != q.dev {
			return response{code: 403}, nil
		}
		rows, err := tx.Query("SELECT n FROM parts WHERE room=? AND id=? ORDER BY n", q.room, q.id)
		if err != nil {
			return response{}, err
		}
		defer rows.Close()
		have := []int{}
		for rows.Next() {
			var n int
			if err := rows.Scan(&n); err != nil {
				return response{}, err
			}
			have = append(have, n)
		}
		if err := rows.Err(); err != nil {
			return response{}, err
		}
		if q.sub == "p" {
			return response{code: 200, body: map[string]any{"have": have, "done": finished != 0}}, nil
		}
		if finished != 0 {
			return response{code: 204}, nil
		}

		count, err := strconv.Atoi(q.Header.Get("X-Ifb-Chunks"))
		targets := []string{}
		for _, name := range strings.Split(q.Header.Get("X-Ifb-To"), ",") {
			dev := strings.TrimSpace(name)
			if !deviceID.MatchString(dev) {
				return response{code: 400}, nil
			}
			if !slices.Contains(targets, dev) {
				targets = append(targets, dev)
			}
			if len(targets) > maxPeers {
				return response{code: 400}, nil
			}
		}
		if err != nil || count < 1 || count > maxChunks {
			return response{code: 400}, nil
		}
		// 块号从零起且唯一，数量和最大块号同时满足才能提交。
		if len(have) != count || have[count-1] != count-1 {
			return response{code: 409, body: map[string]any{"have": have}}, nil
		}

		_, err = tx.Exec(`UPDATE transfers SET finished=?,expires=?,targets=?,manifest=?
            WHERE room=? AND id=?`, q.now, q.now+7*day, strings.Join(targets, ","), q.body, q.room, q.id)
		return response{code: 204, notice: "xfer " + q.id, targets: targets}, err
	}

	if q.Method == "GET" && finished == 0 {
		return response{code: 409}, nil
	}
	targets := strings.Split(to, ",")
	if sender != q.dev && !slices.Contains(targets, q.dev) {
		return response{code: 403}, nil
	}
	if q.Method == "DELETE" && q.sub == "" {
		if sender != q.dev {
			confirmed := strings.FieldsFunc(acked, func(r rune) bool { return r == ',' })
			if !slices.Contains(confirmed, q.dev) {
				confirmed = append(confirmed, q.dev)
			}
			if len(confirmed) < len(targets) {
				_, err = tx.Exec("UPDATE transfers SET acked=? WHERE room=? AND id=?", strings.Join(confirmed, ","), q.room, q.id)
				return response{code: 204}, err
			}
		}
		// 发送方撤回或所有目标均已确认，外键级联清除数据块。
		_, err = tx.Exec("DELETE FROM transfers WHERE room=? AND id=?", q.room, q.id)
		return response{code: 204}, err
	}
	if q.Method != "GET" {
		return response{code: 405}, nil
	}
	var data []byte
	if q.sub == "" {
		err = tx.QueryRow("SELECT manifest FROM transfers WHERE room=? AND id=?", q.room, q.id).Scan(&data)
	} else {
		err = tx.QueryRow("SELECT data FROM parts WHERE room=? AND id=? AND n=?", q.room, q.id, q.sub).Scan(&data)
	}
	if err == sql.ErrNoRows {
		return response{code: 404}, nil
	}
	return response{code: 200, body: data}, err
}
