package main

import (
	"crypto/subtle"
	"database/sql"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"regexp"
	"strings"
	"sync"
	"time"

	_ "modernc.org/sqlite"
)

var (
	roomID   = regexp.MustCompile("^[0-9a-f]{64}$")
	deviceID = regexp.MustCompile("^[0-9A-Za-z_-]{1,64}$")
)

type relay struct {
	db    *sql.DB
	key   string
	mu    sync.Mutex
	rooms map[string]map[string]*peer
}

func openRelay(path, key string) (*relay, error) {
	if !roomID.MatchString(key) {
		return nil, fmt.Errorf("IFBOARD_KEY 必须是 64 位小写十六进制随机数")
	}

	// 请求取消后数据库可能重建连接，每个连接都必须启用级联删除。
	db, err := sql.Open("sqlite", path+"?_pragma=foreign_keys(1)")
	if err != nil {
		return nil, err
	}
	// 单机单连接保证读版本、校验配额和写入在同一事务中串行执行。
	db.SetMaxOpenConns(1)
	_, err = db.Exec(`
        PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS last (
            room TEXT, dev TEXT, ts INTEGER NOT NULL, data BLOB NOT NULL,
            PRIMARY KEY(room,dev));
        CREATE TABLE IF NOT EXISTS rooms (
            room TEXT PRIMARY KEY, hash BLOB NOT NULL, active INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS files (
            room TEXT REFERENCES rooms ON DELETE CASCADE, id TEXT, ver INTEGER NOT NULL,
            ts INTEGER NOT NULL, meta TEXT NOT NULL, data BLOB NOT NULL,
            PRIMARY KEY(room,id));
        CREATE TABLE IF NOT EXISTS transfers (
            room TEXT REFERENCES rooms ON DELETE CASCADE, id TEXT, sender TEXT NOT NULL,
            expires INTEGER NOT NULL, finished INTEGER DEFAULT 0, targets TEXT DEFAULT '',
            acked TEXT DEFAULT '', manifest BLOB, PRIMARY KEY(room,id));
        CREATE TABLE IF NOT EXISTS parts (
            room TEXT, id TEXT, n INTEGER, data BLOB NOT NULL, PRIMARY KEY(room,id,n),
            FOREIGN KEY(room,id) REFERENCES transfers ON DELETE CASCADE);
    `)
	if err != nil {
		db.Close()
		return nil, err
	}
	return &relay{db: db, key: key, rooms: make(map[string]map[string]*peer)}, nil
}

func (s *relay) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	// 向导先确认域名对应自建中继，再单独验证访问密钥。
	if r.Method == http.MethodGet && r.URL.Path == "/ifboard/health" {
		w.Header().Set("Cache-Control", "no-store")
		fmt.Fprintln(w, "ifboard relay ready")
		return
	}

	key, path, ok := strings.Cut(strings.TrimPrefix(r.URL.Path, "/ifboard/"), "/")
	if !ok || subtle.ConstantTimeCompare([]byte(key), []byte(s.key)) != 1 {
		http.NotFound(w, r)
		return
	}
	if path == "" || path == "health" {
		fmt.Fprintln(w, "ifboard relay ok")
		return
	}

	parts := strings.Split(path, "/")
	if len(parts) < 2 || parts[0] != "v1" || !roomID.MatchString(parts[1]) {
		http.NotFound(w, r)
		return
	}
	if len(parts) == 2 {
		s.connect(w, r, parts[1])
		return
	}
	if parts[2] != "f" && parts[2] != "x" {
		http.NotFound(w, r)
		return
	}
	if err := s.store(w, r, parts[1:]); err != nil {
		log.Print("存储操作失败：", err)
		w.WriteHeader(500)
	}
}

func (s *relay) cleanup(now time.Time) error {
	if _, err := s.db.Exec("DELETE FROM last WHERE ts < ?", now.Add(-keep).UnixMilli()); err != nil {
		return err
	}
	if _, err := s.db.Exec("DELETE FROM transfers WHERE expires < ?", now.UnixMilli()); err != nil {
		return err
	}
	_, err := s.db.Exec("DELETE FROM rooms WHERE active < ?", now.Add(-180*24*time.Hour).UnixMilli())
	return err
}

func main() {
	addr := flag.String("listen", "127.0.0.1:9854", "监听地址")
	path := flag.String("db", "relay.db", "SQLite 数据库路径")
	flag.Parse()

	s, err := openRelay(*path, os.Getenv("IFBOARD_KEY"))
	if err != nil {
		log.Fatal(err)
	}
	defer s.db.Close()

	if err := s.cleanup(time.Now()); err != nil {
		log.Fatal(err)
	}
	go func() {
		for now := range time.Tick(time.Minute) {
			if err := s.cleanup(now); err != nil {
				log.Print("清理过期数据失败：", err)
			}
		}
	}()

	server := &http.Server{
		Addr: *addr, Handler: s, ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout: 2 * time.Minute, WriteTimeout: 2 * time.Minute, IdleTimeout: 2 * time.Minute,
	}
	log.Printf("Ifboard 中继已启动，监听 %s", *addr)
	log.Fatal(server.ListenAndServe())
}
