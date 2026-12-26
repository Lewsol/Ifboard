package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

var key = strings.Repeat("a", 64)

func startRelay(t *testing.T, path string) (*relay, string) {
	t.Helper()
	s, err := openRelay(path, key)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(s)
	t.Cleanup(func() { srv.Close(); s.db.Close() })
	return s, srv.URL + "/ifboard/" + key
}

func TestSetupChecksServerBeforeKey(t *testing.T) {
	_, base := startRelay(t, filepath.Join(t.TempDir(), "relay.db"))
	root := strings.TrimSuffix(base, "/"+key)
	for _, test := range []struct {
		url    string
		status int
		body   string
	}{
		{root + "/health", 200, "ifboard relay ready"},
		{base + "/health", 200, "ifboard relay ok"},
		{root + "/" + strings.Repeat("b", 64) + "/health", 404, ""},
		{root + "/v1/" + key, 404, ""},
		{root + "/health/v1/" + key + "/f", 404, ""},
	} {
		r, err := http.Get(test.url)
		if err != nil {
			t.Fatal(err)
		}
		body, err := io.ReadAll(r.Body)
		r.Body.Close()

		if err != nil || r.StatusCode != test.status || (test.body != "" && strings.TrimSpace(string(body)) != test.body) {
			t.Fatalf("%s 返回 %d %q，错误 %v", test.url, r.StatusCode, body, err)
		}
	}
}

func TestClipboard(t *testing.T) {
	s, base := startRelay(t, filepath.Join(t.TempDir(), "relay.db"))

	dial := func(room, dev string) *websocket.Conn {
		t.Helper()
		c, _, err := websocket.DefaultDialer.Dial("ws"+base[4:]+"/v1/"+strings.Repeat(room, 64)+"?dev="+dev, nil)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	read := func(c *websocket.Conn, want string) {
		t.Helper()
		c.SetReadDeadline(time.Now().Add(3 * time.Second))
		_, b, err := c.ReadMessage()
		if err != nil || string(b) != want {
			t.Fatalf("期望 %s，收到 %s，错误 %v", want, b, err)
		}
	}

	a := dial("b", "phone")
	read(a, "replayed")
	if err := a.WriteMessage(websocket.BinaryMessage, []byte("clip")); err != nil {
		t.Fatal(err)
	}
	a.WriteMessage(websocket.TextMessage, []byte("ping"))
	read(a, "pong")
	read(dial("c", "pc"), "replayed")
	b := dial("b", "pc")
	read(b, "clip")
	read(b, "replayed")

	next := dial("b", "pc")
	read(next, "clip")
	read(next, "replayed")
	b.SetReadDeadline(time.Now().Add(time.Second))
	if _, _, err := b.ReadMessage(); !websocket.IsCloseError(err, 4000) {
		t.Fatal(err)
	}

	if err := s.cleanup(time.Now().Add(keep + time.Second)); err != nil {
		t.Fatal(err)
	}
	next.WriteMessage(websocket.TextMessage, []byte("sync"))
	read(next, "replayed")

	for i := 2; i < maxPeers; i++ {
		read(dial("b", strconv.Itoa(i)), "replayed")
	}
	_, resp, err := websocket.DefaultDialer.Dial("ws"+base[4:]+"/v1/"+strings.Repeat("b", 64)+"?dev=extra", nil)
	if err == nil || resp == nil || resp.StatusCode != 429 {
		t.Fatal("超过房间连接数上限时应返回 429")
	}
	resp.Body.Close()
	read(dial("b", "phone"), "replayed")
}

func TestTransferExpiry(t *testing.T) {
	s, base := startRelay(t, filepath.Join(t.TempDir(), "relay.db"))
	root := base + "/v1/" + strings.Repeat("b", 64) + "/x/"
	call := func(method, path string, want int) {
		t.Helper()
		req, err := http.NewRequest(method, root+path, strings.NewReader("data"))
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Authorization", "Bearer "+key)
		req.Header.Set("X-Ifb-Dev", "sender")
		req.Header.Set("X-Ifb-To", "receiver")
		req.Header.Set("X-Ifb-Chunks", "1")
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		if r.StatusCode != want {
			t.Fatalf("%s 返回 %d，期望 %d", method, r.StatusCode, want)
		}
	}

	partial, complete := strings.Repeat("a", 32), strings.Repeat("c", 32)
	call("PUT", partial+"/0", 204)
	call("PUT", complete+"/0", 204)
	call("POST", complete, 204)
	if err := s.cleanup(time.Now().Add(25 * time.Hour)); err != nil {
		t.Fatal(err)
	}
	call("GET", partial+"/p", 404)
	call("GET", complete+"/0", 200)

	if err := s.cleanup(time.Now().Add(8 * 24 * time.Hour)); err != nil {
		t.Fatal(err)
	}
	call("GET", complete+"/0", 404)
	var count int
	if err := s.db.QueryRow("SELECT count(*) FROM parts").Scan(&count); err != nil || count != 0 {
		t.Fatalf("过期传输残留 %d 个块，错误 %v", count, err)
	}
}

func TestStoreRestartAndConflict(t *testing.T) {
	path := filepath.Join(t.TempDir(), "relay.db")
	file := "/v1/" + strings.Repeat("b", 64) + "/f/" + strings.Repeat("c", 32)
	first, base := startRelay(t, path)
	put := func() int {
		req, _ := http.NewRequest("PUT", base+file, strings.NewReader("ciphertext"))
		req.Header.Set("Authorization", "Bearer "+key)
		req.Header.Set("X-Ifb-Meta", "abc")
		req.Header.Set("If-Match", `"0"`)
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Error(err)
			return 0
		}
		r.Body.Close()
		return r.StatusCode
	}
	results := make(chan int, 2)
	for range 2 {
		go func() { results <- put() }()
	}
	a, b := <-results, <-results
	if !((a == 200 && b == 412) || (a == 412 && b == 200)) {
		t.Fatalf("并发写入返回 %d 和 %d", a, b)
	}

	if err := first.db.Close(); err != nil {
		t.Fatal(err)
	}
	second, addr := startRelay(t, path)
	get := func(want int) {
		t.Helper()
		req, _ := http.NewRequest("GET", addr+file, nil)
		req.Header.Set("Authorization", "Bearer "+key)
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		data, err := io.ReadAll(r.Body)
		if err != nil || r.StatusCode != want {
			t.Fatalf("读取失败 %d %v", r.StatusCode, err)
		}
		if want == 200 && (string(data) != "ciphertext" || r.Header.Get("ETag") != `"1"`) {
			t.Fatal("重启后内容或版本不符")
		}
	}
	get(200)
	if err := second.cleanup(time.Now().Add(181 * 24 * time.Hour)); err != nil {
		t.Fatal(err)
	}
	get(404)
}
