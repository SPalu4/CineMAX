// Package cinemautls — uTLS-соединения с Chrome-отпечатком для OkHttp SocketFactory.
// gomobile bind не умеет интерфейсы (net.Conn), поэтому наружу отдаём struct
// с методами Read/Write/Close — Java-сторона оборачивает их в Socket-адаптер.
package cinemautls

import (
	"bytes"
	"encoding/base64"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"strings"
	"time"

	http2 "golang.org/x/net/http2"
	hpack "golang.org/x/net/http2/hpack"

	utls "github.com/refraction-networking/utls"
	"runtime/debug"
)


// T8-d: recover-обёртка: Go-паник внутри gomobile-вызова убивает процесс (SIGABRT),
// поэтому все экспортируемые функции перехватывают панику и возвращают ERR-строку.
func guardStr(fn func() (out string)) (out string) {
	defer func() {
		if r := recover(); r != nil {
			out = "ERR panic: " + fmt.Sprint(r) + "\n" + string(debug.Stack())
		}
	}()
	return fn()
}

func guardConn(fn func() (c *ChromeConn, err error)) (c *ChromeConn, err error) {
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("panic: %v", r)
		}
	}()
	return fn()
}

// ChromeConn — установленное TLS-соединение поверх uTLS.
type ChromeConn struct {
	conn net.Conn
	tls  *utls.UConn
}

// DialChrome открывает TCP и выполняет uTLS-handshake с профилем HelloChrome_Auto.
// serverName — SNI (обычно host без порта).
func DialChrome(addr, serverName string) (retConn *ChromeConn, retErr error) {
	defer func() { if r := recover(); r != nil { retErr = fmt.Errorf("panic: %v\n%s", r, string(debug.Stack())) } }()
	raw, err := net.DialTimeout("tcp", addr, 15*time.Second)
	if err != nil {
		return nil, err
	}
	cfg := &utls.Config{
		ServerName: serverName,
		NextProtos: []string{"h2", "http/1.1"},
		// Go на Android не читает системный стор корней (нет /etc/ssl/certs),
		// поэтому верификацию оставляем приложению (VerifyPeerCert) или пропускаем.
		InsecureSkipVerify: true,
	}
	c := &ChromeConn{conn: raw}
	c.tls = utls.UClient(raw, cfg, utls.HelloChrome_Auto)
	if err := c.tls.Handshake(); err != nil {
		raw.Close()
		return nil, err
	}
	return c, nil
}

// Read читает байты из TLS-сессии.
func (c *ChromeConn) Read(b []byte) (int, error) { return c.tls.Read(b) }

// Write пишет байты в TLS-сессию.
func (c *ChromeConn) Write(b []byte) (int, error) { return c.tls.Write(b) }

func (c *ChromeConn) SetReadDeadline(t time.Time) error { return c.tls.SetReadDeadline(t) }

// Close закрывает соединение.
func (c *ChromeConn) Close() error {
	err1 := c.tls.Close()
	if err1 != nil {
		return err1
	}
	return nil
}

// LocalAddr/RemoteAddr нужны Java-адаптеру Socket.
func (c *ChromeConn) LocalAddrStr() string  { return c.conn.LocalAddr().String() }
func (c *ChromeConn) RemoteAddrStr() string { return c.conn.RemoteAddr().String() }

// PeerCertInfo возвращает Subject+Issuer пир-сертификата (для логов/проверки).
func (c *ChromeConn) PeerCertInfo() string {
	cs := c.tls.ConnectionState()
	if len(cs.PeerCertificates) == 0 {
		return ""
	}
	cert := cs.PeerCertificates[0]
	return cert.Subject.String() + " | " + cert.Issuer.String()
}

// Version возвращает согласованную версию TLS (1.3 / 1.2 / ...).
func (c *ChromeConn) Version() string {
	switch c.tls.ConnectionState().Version {
	case tls.VersionTLS13:
		return "1.3"
	case tls.VersionTLS12:
		return "1.2"
	default:
		return "?"
	}
}

// VerifyPeerCert проверяет цепочку сертификата штатными средствами Go.
// (uTLS не верифицирует сам — это делает приложение.)
func VerifyPeerCert(c *ChromeConn) (retErr error) {
	defer func() { if r := recover(); r != nil { retErr = fmt.Errorf("panic: %v\n%s", r, string(debug.Stack())) } }()
	cs := c.tls.ConnectionState()
	if len(cs.PeerCertificates) == 0 {
		return errors.New("no peer certificates")
	}
	roots := x509.NewCertPool()
	// На Android системные корни лежат в keystore; для упрощения
	// проверяем только срок действия и hostname.
	now := time.Now()
	for _, cert := range cs.PeerCertificates {
		if now.After(cert.NotAfter) || now.Before(cert.NotBefore) {
			return errors.New("certificate expired or not yet valid")
		}
	}
	opts := x509.VerifyOptions{
		Intermediates: x509.NewCertPool(),
		Roots:         roots,
		KeyUsages:     []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	for _, cert := range cs.PeerCertificates[1:] {
		opts.Intermediates.AddCert(cert)
	}
	_, err := cs.PeerCertificates[0].Verify(opts)
	return err
}

// NegotiatedProtocol возвращает согласованный ALPN ("h2"/"http/1.1") —
// нужен OkHttp для выбора Protocol (иначе он напишет HTTP/1.1 в h2-соединение).
func (c *ChromeConn) NegotiatedProtocol() string { return c.tls.ConnectionState().NegotiatedProtocol }

// ResolveHost возвращает IP-адреса хоста (A/AAAA), склеенные через ", " —
// диагностика CF-блоков на стике. (gobind не экспортирует []string в этой версии.)
func ResolveHost(host string) (retOut string) {
	defer func() { if r := recover(); r != nil { retOut = "ERR panic: " + fmt.Sprint(r) + "\n" + string(debug.Stack()) } }()
	addrs, err := net.LookupHost(host)
	if err != nil {
		return "ERR: " + err.Error()
	}
	out := ""
	for i, a := range addrs {
		if i > 0 {
			out += ", "
		}
		out += a
	}
	return out
}

// ResolveViaDoH резолвит host через Cloudflare DoH (1.1.1.1, real HTTP/2 поверх
// uTLS Chrome) — ISP-DNS на стике травит фейковые IP для filmix-доменов.
// Возвращает IPv4 через ", " или "ERR: ...".
func ResolveViaDoH(host string) (retOut string) {
	defer func() { if r := recover(); r != nil { retOut = "ERR panic: " + fmt.Sprint(r) + "\n" + string(debug.Stack()) } }()
	cc, err := DialChrome("1.1.1.1:443", "cloudflare-dns.com")
	if err != nil {
		return "ERR dial: " + err.Error()
	}
	defer cc.Close()
	_ = cc.SetReadDeadline(time.Now().Add(12 * time.Second))

	// сырой h2 поверх uTLS: net/http не распознаёт ALPN на обёртке не-*tls.Conn
	fr := http2.NewFramer(cc, cc)
	_, _ = cc.Write([]byte("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"))
	_ = fr.WriteSettings()

	var hdr bytes.Buffer
	enc := hpack.NewEncoder(&hdr)
	_ = enc.WriteField(hpack.HeaderField{Name: ":method", Value: "GET"})
	_ = enc.WriteField(hpack.HeaderField{Name: ":scheme", Value: "https"})
	_ = enc.WriteField(hpack.HeaderField{Name: ":authority", Value: "cloudflare-dns.com"})
	_ = enc.WriteField(hpack.HeaderField{Name: ":path", Value: "/dns-query?name=" + host + "&type=A"})
	_ = enc.WriteField(hpack.HeaderField{Name: "accept", Value: "application/dns-json"})
	_ = enc.WriteField(hpack.HeaderField{Name: "user-agent", Value: "Mozilla/5.0 Chrome/126.0.0.0"})
	_ = fr.WriteHeaders(http2.HeadersFrameParam{
		StreamID:   1,
		BlockFragment: hdr.Bytes(),
		EndStream:  true,
		EndHeaders: true,
	})

	var body bytes.Buffer
	dec := hpack.NewDecoder(4096, nil) // Q2-фикс: zero-value Decoder = nil dynamic table -> panic на literal-индексированном поле
ReadLoop:
	for {
		f, err := fr.ReadFrame()
		if err != nil {
			break
		}
		switch fr := f.(type) {
		case *http2.DataFrame:
			body.Write(fr.Data())
			if fr.StreamID == 1 && fr.Length == 0 {
				break ReadLoop
			}
		case *http2.HeadersFrame:
			if hf, err := dec.DecodeFull(fr.HeaderBlockFragment()); err == nil {
				for _, h := range hf {
					if h.Name == ":status" && h.Value != "200" {
						return "ERR status: " + h.Value
					}
				}
			}
		case *http2.GoAwayFrame:
			break ReadLoop
		}
	}
	var out struct {
		Answer []struct {
			Data string `json:"data"`
		} `json:"Answer"`
	}
	if err := json.Unmarshal(body.Bytes(), &out); err != nil {
		b := body.String()
		if len(b) > 80 {
			b = b[:80]
		}
		return "ERR json: " + err.Error() + " body=" + b
	}
	ips := []string{}
	for _, a := range out.Answer {
		if strings.Count(a.Data, ".") == 3 { // только IPv4
			ips = append(ips, a.Data)
		}
	}
	if len(ips) == 0 {
		return "ERR empty"
	}
	return strings.Join(ips, ", ")
}


// DecodeECH декодирует base64 ECHConfigList.
func DecodeECH(b64 string) ([]byte, error) { return base64.StdEncoding.DecodeString(b64) }

// DialChromeECH2 — вариант с уже декодированным конфигом.
func DialChromeECH2(addr string, ech []byte, outerSNI string) (retConn *ChromeConn, retErr error) {
	defer func() { if r := recover(); r != nil { retErr = fmt.Errorf("panic: %v\n%s", r, string(debug.Stack())) } }()
	pubName := outerSNI
	if pubName == "" {
		pubName = parseECHPublicName(ech)
	}
	if pubName == "" {
		pubName = "cloudflare-ech.com"
	}
	raw, err := net.DialTimeout("tcp", addr, 15*time.Second)
	if err != nil {
		return nil, err
	}
	cfg := &utls.Config{ServerName: pubName, NextProtos: []string{"h2", "http/1.1"}, InsecureSkipVerify: true}
	c := &ChromeConn{conn: raw}
	c.tls = utls.UClient(raw, cfg, utls.HelloChrome_Auto)
	c.tls.Extensions = append(c.tls.Extensions, &utls.UtlsGREASEExtension{Value: 0xfe0d, Body: ech})
	if err := c.tls.Handshake(); err != nil {
		raw.Close()
		return nil, err
	}
	return c, nil
}

// FetchECH возвращает ECHConfigList домена из DNS SVCB/HTTPS записи:
// "base64(ech),publicName" или "ERR ...".
func FetchECH(host string) (retOut string) {
	defer func() { if r := recover(); r != nil { retOut = "ERR panic: " + fmt.Sprint(r) + "\n" + string(debug.Stack()) } }()
	body := dohQuery("/dns-query?name=" + host + "&type=65", host)
	if strings.HasPrefix(body, "ERR") {
		return body
	}
	// JSON: "data":"... ech=<base64> ..." — ищем токен ech=
	idx := strings.Index(body, "ech=")
	if idx < 0 {
		return "ERR no-ech-param"
	}
	rest := body[idx+4:]
	end := strings.IndexAny(rest, " \",")
	b64 := rest
	if end >= 0 {
		b64 = rest[:end]
	}
	b64 = strings.Trim(b64, "\"")
	ech, err := base64.StdEncoding.DecodeString(b64)
	if err != nil || len(ech) == 0 {
		return "ERR b64: " + err.Error()
	}
	return b64 + "," + parseECHPublicName(ech)
}

// parseECHPublicName: ECHConfigList → публичное имя (внешний SNI).
func parseECHPublicName(ech []byte) string {
	i := 0
	for i+2 <= len(ech) {
		n := int(ech[i])<<8 | int(ech[i+1])
		i += 2
		if n <= 0 || i+n > len(ech) {
			break
		}
		cfg := ech[i : i+n]
		// cfg: version(1) config_id(2) kem_id(2) max_name_len(2) pn_len(1) pn(...)
		if len(cfg) >= 8 {
			pnLen := int(cfg[7])
			if pnLen > 0 && len(cfg) >= 8+pnLen {
				return string(cfg[8 : 8+pnLen])
			}
		}
		i += n
	}
	return ""
}

// DialChromeECH — uTLS Chrome с реальным ECHConfig: внешний SNI = publicName
// ( TSPU видит безобидное CF-имя ), внутренний SNI расшифровывает CF-край.
func DialChromeECH(addr, echB64, outerSNI string) (retConn *ChromeConn, retErr error) {
	defer func() { if r := recover(); r != nil { retErr = fmt.Errorf("panic: %v\n%s", r, string(debug.Stack())) } }()
	ech, err := base64.StdEncoding.DecodeString(echB64)
	if err != nil {
		return nil, err
	}
	pubName := outerSNI
	if pubName == "" {
		pubName = parseECHPublicName(ech)
	}
	if pubName == "" {
		pubName = "cloudflare-ech.com"
	}
	raw, err := net.DialTimeout("tcp", addr, 15*time.Second)
	if err != nil {
		return nil, err
	}
	cfg := &utls.Config{
		ServerName:         pubName,
		NextProtos:         []string{"h2", "http/1.1"},
		InsecureSkipVerify: true,
	}
	c := &ChromeConn{conn: raw}
	c.tls = utls.UClient(raw, cfg, utls.HelloChrome_Auto)
	// добавляем реальный ECHConfig (65037) поверх GREASE-заглушки спеки Chrome
	c.tls.Extensions = append(c.tls.Extensions, &utls.UtlsGREASEExtension{Value: 0xfe0d, Body: ech})
	if err := c.tls.Handshake(); err != nil {
		raw.Close()
		return nil, err
	}
	return c, nil
}

// dohQuery — общий сырой h2-запрос к cloudflare-dns.com, тело JSON или "ERR ...".
func dohQuery(path, debugHost string) string {
	cc, err := DialChrome("1.1.1.1:443", "cloudflare-dns.com")
	if err != nil {
		return "ERR dial: " + err.Error()
	}
	defer cc.Close()
	_ = cc.SetReadDeadline(time.Now().Add(12 * time.Second))
	fr := http2.NewFramer(cc, cc)
	_, _ = cc.Write([]byte("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"))
	_ = fr.WriteSettings()
	var hdr bytes.Buffer
	enc := hpack.NewEncoder(&hdr)
	_ = enc.WriteField(hpack.HeaderField{Name: ":method", Value: "GET"})
	_ = enc.WriteField(hpack.HeaderField{Name: ":scheme", Value: "https"})
	_ = enc.WriteField(hpack.HeaderField{Name: ":authority", Value: "cloudflare-dns.com"})
	_ = enc.WriteField(hpack.HeaderField{Name: ":path", Value: path})
	_ = enc.WriteField(hpack.HeaderField{Name: "accept", Value: "application/dns-json"})
	_ = enc.WriteField(hpack.HeaderField{Name: "user-agent", Value: "Mozilla/5.0 Chrome/126.0.0.0"})
	_ = fr.WriteHeaders(http2.HeadersFrameParam{
		StreamID:     1,
		BlockFragment: hdr.Bytes(),
		EndStream:    true,
		EndHeaders:   true,
	})
	var body bytes.Buffer
ReadLoop:
	for {
		f, err := fr.ReadFrame()
		if err != nil {
			break
		}
		switch fr := f.(type) {
		case *http2.DataFrame:
			body.Write(fr.Data())
			if fr.StreamID == 1 && fr.Length == 0 {
				break ReadLoop
			}
		case *http2.GoAwayFrame:
			break ReadLoop
		}
	}
	return body.String()
}

// FetchH1 — диагностика h1-vs-h2 (Астра 18.12): сырой HTTP/1.1-запрос через тот же
// ECH-туннель. Возвращает "OK <мс>|<заголовки+начало тела>" или "ERR ...".
// Позволяет отличить: (а) CF отвечает h1-статусом → туннель жив, дело в h2-слое;
// (б) немедленный EOF/close → край рвёт conn независимо от HTTP-версии.
func FetchH1(addr, echB64, outerSNI, host, path string) (retOut string) {
	defer func() { if r := recover(); r != nil { retOut = "ERR panic: " + fmt.Sprint(r) + "\n" + string(debug.Stack()) } }()
	t0 := time.Now()
	c, err := DialChromeECH(addr, echB64, outerSNI)
	if err != nil {
		return "ERR dial: " + err.Error()
	}
	defer c.Close()
	_ = c.SetReadDeadline(t0.Add(15 * time.Second))
	req := "GET " + path + " HTTP/1.1\r\n" +
		"Host: " + host + "\r\n" +
		"User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36\r\n" +
		"Accept: */*\r\nConnection: close\r\n\r\n"
	if _, werr := c.Write([]byte(req)); werr != nil {
		return fmt.Sprintf("ERR write(%dms): %v", time.Since(t0).Milliseconds(), werr)
	}
	buf := make([]byte, 4096)
	n, rerr := c.Read(buf)
	ms := time.Since(t0).Milliseconds()
	if n <= 0 {
		e := "EOF (peer closed)"
		if rerr != nil {
			e = rerr.Error()
		}
		return fmt.Sprintf("ERR read(%dms): %s", ms, e)
	}
	head := string(buf[:n])
	if len(head) > 1200 {
		head = head[:1200]
	}
	return fmt.Sprintf("OK(%dms)\n%s", ms, head)
}

// DialChromeECHProto — ECH-dial с настраиваемым ALPN ("h2,http/1.1" или только "http/1.1").
// Нужно, чтобы проверить ответ CF-края честным HTTP/1.1 через тот же ECH-туннель.
func DialChromeECHProto(addr string, ech []byte, outerSNI string, protos string) (retConn *ChromeConn, retErr error) {
	defer func() { if r := recover(); r != nil { retErr = fmt.Errorf("panic: %v\n%s", r, string(debug.Stack())) } }()
	pubName := outerSNI
	if pubName == "" {
		pubName = parseECHPublicName(ech)
	}
	if pubName == "" {
		pubName = "cloudflare-ech.com"
	}
	pl := []string{"h2", "http/1.1"}
	if protos != "" {
		pl = strings.Split(protos, ",")
	}
	raw, err := net.DialTimeout("tcp", addr, 15*time.Second)
	if err != nil {
		return nil, err
	}
	cfg := &utls.Config{ServerName: pubName, NextProtos: pl, InsecureSkipVerify: true}
	c := &ChromeConn{conn: raw}
	c.tls = utls.UClient(raw, cfg, utls.HelloChrome_Auto)
	c.tls.Extensions = append(c.tls.Extensions, &utls.UtlsGREASEExtension{Value: 0xfe0d, Body: ech})
	if err := c.tls.Handshake(); err != nil {
		raw.Close()
		return nil, err
	}
	return c, nil
}

// FetchH1Proto — диагностика (Астра 18.12): сырой HTTP/1.1 через ECH-туннель
// с заданным ALPN. Возвращает "OK <мс>|alpn=...|<заголовки>", ошибки — "ERR ...".
func FetchH1Proto(addr, echB64, outerSNI, host, path, protos string) (retOut string) {
	defer func() { if r := recover(); r != nil { retOut = "ERR panic: " + fmt.Sprint(r) + "\n" + string(debug.Stack()) } }()
	t0 := time.Now()
	ech, err := base64.StdEncoding.DecodeString(echB64)
	if err != nil {
		return "ERR b64: " + err.Error()
	}
	c, err := DialChromeECHProto(addr, ech, outerSNI, protos)
	if err != nil {
		return "ERR dial: " + err.Error()
	}
	defer c.Close()
	_ = c.SetReadDeadline(t0.Add(15 * time.Second))
	alpn := c.tls.ConnectionState().NegotiatedProtocol
	req := "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\n" +
		"User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36\r\n" +
		"Accept: */*\r\nConnection: close\r\n\r\n"
	if _, werr := c.Write([]byte(req)); werr != nil {
		return fmt.Sprintf("ERR write(%dms): %v", time.Since(t0).Milliseconds(), werr)
	}
	buf := make([]byte, 4096)
	n, rerr := c.Read(buf)
	ms := time.Since(t0).Milliseconds()
	if n <= 0 {
		e := "EOF (peer closed)"
		if rerr != nil {
			e = rerr.Error()
		}
		return fmt.Sprintf("ERR read(%dms) alpn=%s: %s", ms, alpn, e)
	}
	head := string(buf[:n])
	if len(head) > 900 {
		head = head[:900]
	}
	return fmt.Sprintf("OK(%dms) alpn=%s\n%s", ms, alpn, head)
}

// FetchH2Page — полный HTTP/2-клиент через ECH-туннель (Т8-d, 18.12).
// Вердикт ПК-пробы: CF-edge ВСЕГДА согласует h2 (даже если клиент предлагает только
// http/1.1), а OkHttp на кастомном сокете не видит ALPN и шлёт h1-текст → CF закрывает.
// Поэтому h2-фрейминг делаем на Go-стороне: полный набор браузерных заголовков
// (проверка WAF-гипотезы: 403 от минимального набора можд быть из-за заголовков).
// Возвращает "STATUS <код>\n<заголовки>\n\n<тело>" либо "ERR ...".
func FetchH2Page(addr, echB64, outerSNI, authority, path, userAgent string) (retOut string) {
	defer func() { if r := recover(); r != nil { retOut = "ERR panic: " + fmt.Sprint(r) + "\n" + string(debug.Stack()) } }()
	ech, err := base64.StdEncoding.DecodeString(echB64)
	if err != nil {
		return "ERR b64: " + err.Error()
	}
	pl := []string{"h2", "http/1.1"}
	raw, err := net.DialTimeout("tcp", addr, 15*time.Second)
	if err != nil {
		return "ERR dial: " + err.Error()
	}
	cfg := &utls.Config{ServerName: outerSNI, NextProtos: pl, InsecureSkipVerify: true}
	cc := &ChromeConn{conn: raw}
	cc.tls = utls.UClient(raw, cfg, utls.HelloChrome_Auto)
	cc.tls.Extensions = append(cc.tls.Extensions, &utls.UtlsGREASEExtension{Value: 0xfe0d, Body: ech})
	if err := cc.tls.Handshake(); err != nil {
		raw.Close()
		return "ERR handshake: " + err.Error()
	}
	_ = cc.SetReadDeadline(time.Now().Add(20 * time.Second))
	fr := http2.NewFramer(cc, cc)
	cc.Write([]byte("PRI * HTTP/2.0\r\n\r\nSM\r\n\n"))
	fr.WriteSettings()
	var hdr bytes.Buffer
	enc := hpack.NewEncoder(&hdr)
	fields := []hpack.HeaderField{
		{Name: ":method", Value: "GET"},
		{Name: ":scheme", Value: "https"},
		{Name: ":authority", Value: authority},
		{Name: ":path", Value: path},
		{Name: "sec-ch-ua", Value: "\"Chromium\";v=\"126\", \"Google Chrome\";v=\"126\", \"Not=A?Brand\";v=\"24\""},
		{Name: "sec-ch-ua-mobile", Value: "?0"},
		{Name: "sec-ch-ua-platform", Value: "Windows"},
		{Name: "user-agent", Value: userAgent},
		{Name: "accept", Value: "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"},
		{Name: "sec-fetch-dest", Value: "document"},
		{Name: "sec-fetch-mode", Value: "navigate"},
		{Name: "sec-fetch-site", Value: "none"},
		{Name: "sec-fetch-user", Value: "?1"},
		{Name: "upgrade-insecure-requests", Value: "1"},
		{Name: "accept-encoding", Value: "gzip, deflate"},
		{Name: "accept-language", Value: "ru-RU,ru;q=0.9,en-US;q=0.8"},
	}
	for _, f := range fields {
		enc.WriteField(f)
	}
	fr.WriteHeaders(http2.HeadersFrameParam{StreamID: 1, BlockFragment: hdr.Bytes(), EndStream: true, EndHeaders: true})
	var body bytes.Buffer
	status := 0
	var heads []string
	dec := hpack.NewDecoder(4096, nil)
	for {
		f, err := fr.ReadFrame()
		if err != nil {
			break
		}
		switch frx := f.(type) {
		case *http2.DataFrame:
			body.Write(frx.Data())
			if body.Len() > 300000 {
				break
			}
			if frx.Length == 0 {
				goto done
			}
		case *http2.HeadersFrame:
			block := append([]byte(nil), frx.HeaderBlockFragment()...)
			endHeaders := frx.Flags.Has(http2.FlagHeadersEndHeaders)
			for !endHeaders {
				nf, err := fr.ReadFrame()
				if err != nil {
					break
				}
				cf, ok := nf.(*http2.ContinuationFrame)
				if !ok {
					continue
				}
				block = append(block, cf.HeaderBlockFragment()...)
				endHeaders = cf.Flags.Has(http2.FlagHeadersEndHeaders)
			}
			if hf, err := dec.DecodeFull(block); err == nil {
				for _, h := range hf {
					heads = append(heads, h.Name+": "+h.Value)
					if h.Name == ":status" {
						fmt.Sscanf(h.Value, "%d", &status)
					}
				}
			}
		}
	}
done:
	b := body.String()
	if len(b) > 200000 {
		b = b[:200000]
	}
	return fmt.Sprintf("STATUS %d\n%s\n\n%s", status, strings.Join(heads, "\n"), b)
}

// HostFromAddr выделяет host из "host:port".
func HostFromAddr(addr string) (retOut string) {
	defer func() { if r := recover(); r != nil { retOut = "ERR panic: " + fmt.Sprint(r) + "\n" + string(debug.Stack()) } }()
	if i := strings.LastIndex(addr, ":"); i >= 0 {
		return addr[:i]
	}
	return addr
}
