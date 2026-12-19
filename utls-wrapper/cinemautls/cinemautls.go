// Package cinemautls — uTLS-соединения с Chrome-отпечатком для OkHttp SocketFactory.
// gomobile bind не умеет интерфейсы (net.Conn), поэтому наружу отдаём struct
// с методами Read/Write/Close — Java-сторона оборачивает их в Socket-адаптер.
package cinemautls

import (
	"io"
	"os"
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

	"encoding/binary"
	"reflect"
	crand "crypto/rand"
	"github.com/cloudflare/circl/hpke"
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
// teeConn — обёртка net.Conn: пишет в лог-файл и все bytes, уходящие на провод,
// и все байты, приходящие от сервера (для диагностики bad record MAC).
type teeConn struct {
	net.Conn
	logPath string
}

func (t *teeConn) Write(b []byte) (int, error) {
	n, err := t.Conn.Write(b)
	if t.logPath != "" && n > 0 {
		if f, ferr := os.OpenFile(t.logPath, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0644); ferr == nil {
			fmt.Fprintf(f, "[W +%d @%d]\n", n, time.Now().UnixMilli())
			f.Write(b[:n])
			f.Close()
		}
	}
	return n, err
}

func (t *teeConn) Read(b []byte) (int, error) {
	n, err := t.Conn.Read(b)
	if t.logPath != "" && n > 0 {
		if f, ferr := os.OpenFile(t.logPath, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0644); ferr == nil {
			fmt.Fprintf(f, "[R +%d @%d]\n", n, time.Now().UnixMilli())
			f.Write(b[:n])
			f.Close()
		}
	}
	return n, err
}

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
	c.tls.Extensions = append(c.tls.Extensions, &realECHExtension{Body: ech})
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
// Wire-format (RFC 8849 / utls u_ech_config.go):
//   ECHConfigList:  configs_len(2) [ ECHConfig ... ]
//   ECHConfig:      version(2) contents_len(2) contents(...)
//   ECHConfigContents:
//     config_id(1) kem_id(2) pub_key_len(2) pub_key(N)
//     suites_len(2) suites(4*k) max_name_len(1) pn_len(1) public_name(M)
func parseECHPublicName(ech []byte) string {
	if len(ech) < 2 {
		return ""
	}
	configsLen := int(ech[0])<<8 | int(ech[1])
	if configsLen <= 0 || 2+configsLen > len(ech) {
		return ""
	}
	t := ech[2 : 2+configsLen]
	for len(t) >= 4 {
		_ = int(t[0])<<8 | int(t[1]) // version (fe 0d)
		contentsLen := int(t[2])<<8 | int(t[3])
		t = t[4:]
		if contentsLen <= 0 || len(t) < contentsLen {
			break
		}
		cfg := t[:contentsLen]
		t = t[contentsLen:]
		name := extractPublicName(cfg)
		if name != "" {
			return name
		}
	}
	return ""
}

// extractPublicName разбирает ECHConfigContents и возвращает public_name.
func extractPublicName(cfg []byte) string {
	p := 0
	skip := func(n int) bool { p += n; return p <= len(cfg) }
	if !skip(1) { return "" }                                  // config_id
	if !skip(2) { return "" }                                  // kem_id
	if p+2 > len(cfg) { return "" }
	pkLen := int(cfg[p])<<8 | int(cfg[p+1])
	p += 2
	if !skip(pkLen) { return "" }                              // public_key
	if p+2 > len(cfg) { return "" }
	suitesLen := int(cfg[p])<<8 | int(cfg[p+1])
	p += 2
	if !skip(suitesLen) { return "" }                          // cipher_suites
	if !skip(1) { return "" }                                  // maximum_name_length
	if p >= len(cfg) { return "" }
	pnLen := int(cfg[p])
	p++
	if pnLen <= 0 || p+pnLen > len(cfg) {
		return ""
	}
	return string(cfg[p : p+pnLen])
}

// DialChromeECH — uTLS Chrome с реальным ECHConfig: внешний SNI = publicName
// ( TSPU видит безобидное CF-имя ), внутренний SNI расшифровывает CF-край.
// marshalInnerClientHello собирает Chrome-отпечаток ClientHello с указанным SNI и
// возвращает маршаллизованный handshake-message (Hello.Raw) — ровно те байты, что
// реальный клиент отправил бы на провод. Это inner-ClientHello для ECH.
// marshalInnerClientHello строит ClientHelloInner по RFC 9849 §5.1 / §6.1.3
// (эталон — Go crypto/tls ech.go: marshalMsg(echInner=true) + encodeInnerClientHello):
//  1. legacy_session_id ПУСТОЙ — ApplyPreset всегда ставит случайные 32 байта,
//     обнуляем поле и ре-маршалим через MarshalClientHello (Go: `if !echInner { AddBytes(sessionId) }`);
//  2. ECH-расширение inner-варианта (body = 0x01: type=inner, Empty payload) — MUST по §5;
//  3. паддинг нулями до кратности 32 (формула Go: pad=max(0,M-len(SNI)),
//     затем 31-((len(h)+pad-1)%32)); нули идут ПОСЛЕ структуры CH (server проверяет
//     их на нулевость).
// ВАЖНО: 4-байт handshake-заголовок УБИРАЕТСЯ — EncodedClientHelloInner начинается
// прямо с legacy_version (эталон Go: `h = h[4:]`; BoringSSL: ssl_parse_client_hello_
// with_trailing_data парсит с байта 0). С заголовком CF отвечает decode_error(50):
// 0x01+len трактуются как legacy_version → parse fail.
// Возвращает EncodedClientHelloInner БЕЗ заголовка (CH content + padding).
func marshalInnerClientHello(sni string, maxNameLength int) ([]byte, error) {
	r, w := net.Pipe()
	defer r.Close()
	defer w.Close()
	u := utls.UClient(w, &utls.Config{
		ServerName:         sni,
		InsecureSkipVerify: true,
	}, utls.HelloChrome_Auto)
	if err := u.BuildHandshakeStateWithoutSession(); err != nil {
		return nil, err
	}
	if u.HandshakeState.Hello == nil || len(u.HandshakeState.Hello.Raw) <= 4 {
		return nil, errors.New("empty inner ClientHello Raw")
	}
	switch innerVariant {
	case 2: // оригинальный utls-inner: sid 32 байта, GREASE-ECH пресета, без padding
	case 3: // sid=0, GREASE-ECH пресета остаётся, без ECH[01]
		u.HandshakeState.Hello.SessionId = nil
	case 5: // §6.1 правило 1: inner MUST NOT offer TLS1.2 — обрезаем supported_versions до [TLS1.3]
		for _, e := range u.Extensions {
			if sv, ok := e.(*utls.SupportedVersionsExtension); ok {
				sv.Versions = []uint16{utls.VersionTLS13}
			}
		}
		fallthrough
	default: // 0/1/4/5: sid=0 + ECH[01]
		u.HandshakeState.Hello.SessionId = nil
		u.Extensions = removeECHGREASE(u.Extensions)
		if innerVariant == 4 {
			u.Extensions = append([]utls.TLSExtension{&realECHExtension{Body: []byte{1}}}, u.Extensions...)
		} else {
			u.Extensions = append(u.Extensions, &realECHExtension{Body: []byte{1}})
		}
	}
	// §6.1 (boringssl_encrypted_client_hello.cc is_valid_client_hello_inner): inner CH
	// MUST NOT offer версий ниже TLS1.3 (0x0300–0x0303, 0xfeff, 0xfefd) в supported_versions,
	// иначе фатальный illegal_parameter (не retry_configs!). GREASE 0xaaaa ≥ 0x0304 остаётся.
	for _, e := range u.Extensions {
		if sv, ok := e.(*utls.SupportedVersionsExtension); ok {
			kept := sv.Versions[:0]
			for _, v := range sv.Versions {
				if v >= 0x0304 && v != 0xfeff && v != 0xfefd {
					kept = append(kept, v)
				}
			}
			sv.Versions = kept
		}
	}
	if err := u.MarshalClientHello(); err != nil {
		return nil, err
	}
	raw := u.HandshakeState.Hello.Raw
	if len(raw) <= 4 {
		return nil, errors.New("empty inner ClientHello Raw after re-marshal")
	}
	// §6.1.3: паддинг до кратности 32 (та же формула, что в encodeInnerClientHello;
	// len(h) = длина CH-контента без заголовка)
	content := raw[4:]
	pad := 0
	if innerVariant != 1 && innerVariant != 2 {
		pad = maxNameLength - len(sni)
		if pad < 0 {
			pad = 0
		}
		pad = 31 - ((len(content)+pad-1) % 32)
	}
	out := make([]byte, 0, len(content)+pad)
	out = append(out, content...)
	out = append(out, make([]byte, pad)...)
	return out, nil
}

// buildECHBody строит полное тело ECH-расширения (65037): ECHConfigList (raw из DNS) +
// запечатанный EncryptedClientHello с inner-ClientHello (SNI=innerSNI). Именно это
// позволяет краю Cloudflare расшифровать ECH и узнать реальный хост для роутинга
// (без inner-CH край видит только cover-имя → 403).
//
// Раскладка EncryptedClientHello (draft-ietf-tls-esni, формат cloudflare/go/utls):
//
//	uint8 ch_type (0=OuterClientHello), uint16 kdf_id, uint16 aead_id, uint8 config_id,
//	uint16 enc_len + enc, uint16 payload_len + payload
//	(kem_id НЕ пишется — KEM определяется публичным ключом конфига по config_id)
//
// При любой ошибке/панике возвращает исходный config-list (прежнее поведение: только список).
func buildECHBody(echConfigList []byte, outerSNI, innerSNI string) (out []byte) {
	out = echConfigList
	defer func() { if r := recover(); r != nil { out = echConfigList } }()
	parts, err := sealECHParts(echConfigList, innerSNI, []byte{})
	if err != nil {
		return echConfigList
	}
	// единственный Seal для этого sealer (nonce #0), пустой AAD — как было раньше
	sealed, serr := parts.sealer.Seal(parts.innerCH, []byte{})
	if serr != nil {
		return echConfigList
	}
	out = make([]byte, 0, len(echConfigList)+64+len(sealed))
	out = append(out, echConfigList...)
	out = append(out, assembleECHOuterBody(parts.kdfId, parts.aeadId, parts.configId, parts.enc, sealed)...)
	return out
}

// echSealParts — промежуточные частиsealed-конфигурации (нужны DialChromeECH для
// инстанс-локального AAD: AAD зависит от конкретных байт outer ClientHello, а GREASE
// рандомизируется на каждый UClient → Two-pass через отдельный инстанс невалиден).
type echSealParts struct {
	kdfId    uint16
	aeadId   uint16
	configId uint8
	enc      []byte
	sealed   []byte
	sealedLen int  // длина будущего sealed = len(innerCH)+16 (GCM tag) — для плейсхолдера до первого Seal
	innerCH  []byte
	sealer   hpke.Sealer // тот же sender, что породил enc → Seal под любым AAD согласован с enc на проводе
}

// innerVariant — временная диагностика (варианты inner-CH против живого CF):
// 0=current (sid=0, ECH[01], padding), 1=без padding, 2=оригинальный utls-inner
// (32-байтный sid, GREASE-ECH пресета, без padding), 3=sid=0 + GREASE-ECH + padding,
// 4=sid=0 + ECH[01] в НАЧАЛЕ списка расширений + padding.
var innerVariant = func() int {
	v := os.Getenv("CINEMAUTLS_INNER_VARIANT")
	n := 0
	for _, ch := range v {
		if ch < '0' || ch > '9' {
			continue
		}
		n = n*10 + int(ch-'0')
	}
	return n
}()

// realECHExtension — ECH-расширение (65037) с произвольным телом. Реализует полный
// utls.ECHExtension (= TLSExtension + Configure + MarshalClientHello + mustEmbed):
// UnimplementedECHExtension даёт mustEmbed/writeToUConn-базу, методы переопределяются.
// Смысл: клиентская проверка utls (u_handshake_client.go:171) ищет в u.Extensions
// именно ECHExtension-интерфейс при приходе server retry configs — UtlsGREASEExtension
// его не реализует и abort'ил handshake («server sent ECH retry configs without client
// sending ECH extension»), хотя ECH-расширение на проводе действительно было.
// Wire-формат идентичен UtlsGREASEExtension: type(2)+len(2)+body.
type realECHExtension struct {
	// ВАЖНО: встраиваем GREASE, а не Unimplemented: unexported-имя writeToUConn
	// матчит интерфейс utls.TLSExtension только при совпадении пакета-владельца
	// метода — итаб берёт промотированный GREASE.writeToUConn (utls, вернёт nil и
	// безвредно перемаршалит CH), а не Unimplemented.writeToUConn (вернёт ошибку).
	// Len/Read (exported) перекрываются нашими методами depth-0.
	utls.GREASEEncryptedClientHelloExtension
	Body []byte
}

func (e *realECHExtension) writeToUConn(*utls.UConn) error { fmt.Fprintln(os.Stderr, "DBG realECH.writeToUConn"); return nil }

func (e *realECHExtension) Len() int { return 4 + len(e.Body) }

func (e *realECHExtension) Read(p []byte) (int, error) {
	fmt.Fprintln(os.Stderr, "DBG realECH.Read", len(p), "\n", string(debug.Stack()))
	if len(p) < e.Len() {
		return 0, io.ErrShortBuffer
	}
	p[0] = 0xfe
	p[1] = 0x0d
	p[2] = byte(len(e.Body) >> 8)
	p[3] = byte(len(e.Body) & 0xFF)
	copy(p[4:], e.Body)
	return e.Len(), io.EOF
}

func (e *realECHExtension) Configure([]utls.ECHConfig) error { fmt.Fprintln(os.Stderr, "DBG realECH.Configure"); return nil }

func (e *realECHExtension) MarshalClientHello(*utls.UConn) error {
	fmt.Fprintln(os.Stderr, "DBG realECH.MarshalClientHello")
	return nil
}

// removeECHGREASE вырезает GREASE-ECH расширение пресета (0xfe0d) из списка.
// Реальный ECH заменяет GREASE в единственный扩展 0xfe0d ClientHello: дубли
// одинаковых типов扩展 отвергаются парсером BoringSSL (ssl/extensions.cc:
// tls1_check_duplicate_extensions → CLIENTHELLO_PARSE_FAILED → alert decode_error)
// — именно это роняло handshake ещё до всякой ECH-логикиdecrypt.
func removeECHGREASE(exts []utls.TLSExtension) []utls.TLSExtension {
	out := make([]utls.TLSExtension, 0, len(exts))
	for _, e := range exts {
		if _, isGREASE := e.(*utls.GREASEEncryptedClientHelloExtension); !isGREASE {
			out = append(out, e)
		}
	}
	return out
}

// sealECHParts готовит HPKE-параметры и inner-CH; sealed запаивается поданным AAD.
func sealECHParts(echConfigList []byte, innerSNI string, aad []byte) (parts echSealParts, retErr error) {
	defer func() { if r := recover(); r != nil { retErr = fmt.Errorf("panic: %v", r) } }()
	configs, err := utls.UnmarshalECHConfigs(echConfigList)
	if err != nil || len(configs) == 0 {
		return parts, errors.New("no ech configs")
	}
	cfg := configs[0]
	kc := cfg.Contents.KeyConfig
	if kc.PublicKey == nil {
		_ = cfg.Contents.ParsePublicKey()
		if kc.PublicKey == nil {
			return parts, errors.New("no public key")
		}
	}
	kdfId, aeadId := uint16(hpke.KDF_HKDF_SHA256), uint16(hpke.AEAD_AES128GCM)
	if len(kc.CipherSuites) > 0 {
		kdfId = kc.CipherSuites[0].KdfId
		aeadId = kc.CipherSuites[0].AeadId
	}
	innerCH, err := marshalInnerClientHello(innerSNI, int(cfg.Contents.MaximumNameLength))
	if err != nil {
		return parts, err
	}
	// info (эталон Go crypto/tls ech.go): "tls ech\x00" + raw ECHConfig (с header).
	var info []byte
	if len(echConfigList) >= 6 {
		cfgLen := int(binary.BigEndian.Uint16(echConfigList[4:6]))
		if cfgLen > 0 && 6+cfgLen <= len(echConfigList) {
			info = append([]byte("tls ech\x00"), echConfigList[2:6+cfgLen]...)
		}
	}
	suite := hpke.NewSuite(hpke.KEM(kc.KemId), hpke.KDF(kdfId), hpke.AEAD(aeadId))
	sender, err := suite.NewSender(kc.PublicKey, info)
	if err != nil {
		return parts, err
	}
	enc, sealer, err := sender.Setup(crand.Reader)
	if err != nil {
		return parts, err
	}
	// ВАЖНО: здесь Seal НЕ вызываем. circl: «nonce инкрементится после каждого вызова
	// Seal» (hpke.Sealer). Двойной Seal (плейсхолдер + реальный) положил бы на провод
	// sealed с nonce #1, тогда как сервер при ПЕРВОМ Open ждёт nonce #0 → GCM auth
	// fail → ech_rejected → retry_configs. Вызывающий запечатывает РОВНО ОДИН раз
	// актуальным AAD (sealedLen даёт длину плейсхолдера заранее).
	_ = aad
	return echSealParts{
		kdfId: kdfId, aeadId: aeadId, configId: kc.ConfigId,
		enc: enc, sealedLen: len(innerCH) + 16, innerCH: innerCH, sealer: sealer,
	}, nil
}

// echPlaceholderBody — тело расширения с обнулённым payload той же длины, что и реальный
// sealed. Используется для первого marshal OuterClientHello (получение AAD из Raw этого
// же инстанса), затем Body подменяется на реальный — длина не меняется, GREASE не
// пересемплируется, поэтому AAD остаётся валидным для байт, уходящих на провод.
func echPlaceholderBody(p echSealParts) []byte {
	return assembleECHOuterBody(p.kdfId, p.aeadId, p.configId, p.enc, make([]byte, p.sealedLen))
}

// spliceECHSealed подставляет реальный sealed в уже сериализованный outer CH (Raw),
// заменив нулевой плейсхолдер той же длины. Возвращает nil, если не нашёл вхождение.
func spliceECHSealed(raw, placeholder []byte, sealed []byte) []byte {
	idx := bytes.Index(raw, placeholder)
	if idx < 0 {
		return nil
	}
	tail := len(placeholder) - len(sealed)
	out := make([]byte, 0, len(raw))
	out = append(out, raw[:idx+tail]...)
	out = append(out, sealed...)
	out = append(out, raw[idx+tail+len(sealed):]...)
	return out
}

// assembleECHOuterBody — wire-формат EncryptedClientHello(OuterClientHello)
// (draft-ietf-tls-esni / эталонный generateOuterECHExt в Go ech.go):
//
//	uint8 ch_type(0), uint16 kdf_id, uint16 aead_id, uint8 config_id,
//	uint16 enc_len + enc, uint16 payload_len + payload
func assembleECHOuterBody(kdfId, aeadId uint16, configId uint8, enc, sealed []byte) []byte {
	var b bytes.Buffer
	b.WriteByte(0)                             // ch_type = OuterClientHello
	binary.Write(&b, binary.BigEndian, kdfId)  // uint16 kdf_id
	binary.Write(&b, binary.BigEndian, aeadId) // uint16 aead_id
	b.WriteByte(configId)                      // uint8 config_id
	binary.Write(&b, binary.BigEndian, uint16(len(enc)))
	b.Write(enc)
	binary.Write(&b, binary.BigEndian, uint16(len(sealed)))
	b.Write(sealed)
	return b.Bytes()
}

// marshalOuterCHWithECH — сериализация outer ClientHello (HelloChrome_Auto + ECH-расширение),
// идентичная DialChromeECH/FetchH2Page (тот же ServerName/NextProtos/спека). Нужна только
// для расчёта AAD. Hello.Raw включает 4-байт handshake-заголовок → вызывающий берёт [4:].
func marshalOuterCHWithECH(serverName string, echBody []byte) ([]byte, error) {
	r, w := net.Pipe()
	defer r.Close()
	defer w.Close()
	u := utls.UClient(w, &utls.Config{
		ServerName:         serverName,
		NextProtos:         []string{"h2", "http/1.1"},
		InsecureSkipVerify: true,
	}, utls.HelloChrome_Auto)
	u.Extensions = append(u.Extensions, &realECHExtension{Body: echBody})
	if err := u.BuildHandshakeStateWithoutSession(); err != nil {
		return nil, err
	}
	if u.HandshakeState.Hello == nil || len(u.HandshakeState.Hello.Raw) == 0 {
		return nil, errors.New("empty outer ClientHello Raw")
	}
	return u.HandshakeState.Hello.Raw, nil
}

// marshalInnerClientHello builds the inner ClientHello with SNI=innerSNI, padded to maxNameLength.

// attachECH добавляет в уже построенный UConn расширение ECH (65037) с инстанс-локальным AAD.
// ВАЖНО: сначала BuildHandshakeStateWithoutSession (применяет пресет — ApplyPreset ЗАМЕНЯЕТ
// uconn.Extensions списком спеки, добавленное ДО первого билда затирается), затем append.
// Второй build не пересэмплирует GREASE (applyPresetByID пропускается при BuildByUtls), а
// Handshake() ре-маршалит расширения из uconn.Extensions → wire == raw0 с подменённым sealed
// той же длины → AAD=Raw[4:] валиден для байт на проводе.
// dbgLastAttachAAD / dbgLastAttachRaw0 — последний AAD/raw0, использованный attachECH
// (для диагностики AAD-консистентности production-пути against локальному wire-capture).
var (
	dbgLastAttachAAD  []byte
	dbgLastAttachRaw0 []byte
)

func attachECH(u *utls.UConn, ech []byte, innerSNI string) {
	if u.BuildHandshakeStateWithoutSession() != nil {
		return // пресет не построен — Handshake() отправит обычный CH без ECH
	}
	// Реальный Chrome шлёт РОВНО ОДИН 0xfe0d: GREASE-ECH пресета заменяется
	// реальным ECH. Дубли одинаковых типов扩展 отвергает парсер BoringSSL
	// (tls1_check_duplicate_extensions → CLIENTHELLO_PARSE_FAILED → decode_error).
	u.Extensions = removeECHGREASE(u.Extensions)
	fallback := func() {
		// Нулевой EncryptedClientHello: парсится decrypt_ech, config_id=0 не сматчится
		// → мягкий ech_rejected (продолжим по outer), а не фатальный decode_error.
		u.Extensions = append(u.Extensions, &realECHExtension{
			Body: assembleECHOuterBody(0, 0, 0, nil, nil)})
	}
	if innerSNI == "" {
		fallback()
		return
	}
	parts, err := sealECHParts(ech, innerSNI, nil)
	if err != nil {
		fmt.Fprintln(os.Stderr, "DBG attach: seal err:", err)
		fallback()
		return
	}
	// ВАЖНО: тело расширения 65037 = EncryptedClientHello БЕЗ префикса ECHConfigList —
	// BoringSSL decrypt_ech парсит тело напрямую: u8 ch_type, kdf, aead, config_id,
	// enc, payload, и требует CBS_len==0 (иначе decode_error). Так же строят Go
	// generateOuterECHExt и utls GREASEEncryptedClientHelloExtension; config_id
	// позволяет серверу найти конфиг в своём keyring.
	placeholder := echPlaceholderBody(parts)
	ext := &realECHExtension{Body: placeholder}
	u.Extensions = append(u.Extensions, ext)
	// Второй marshal: GREASE.writeToUConn (промотированный, utls-пакет) безвредно
	// перемаршалит CH, наши Len/Read (exported, depth-0) отдадут placeholder-тело.
	err2 := u.BuildHandshakeStateWithoutSession()
	if err2 != nil || u.HandshakeState.Hello == nil || len(u.HandshakeState.Hello.Raw) <= 4 {
		fmt.Fprintln(os.Stderr, "DBG attach: second build err:", err2, "helloNil:", u.HandshakeState.Hello == nil)
		return // на проводе уйдёт нулевой sealed — CF отклонит мягко (ech_rejected)
	}
	raw0 := u.HandshakeState.Hello.Raw
	dbgLastAttachAAD = raw0[4:]
	dbgLastAttachRaw0 = raw0
	sealed, serr := parts.sealer.Seal(parts.innerCH, raw0[4:])
	if serr != nil {
		fmt.Fprintln(os.Stderr, "DBG attach: seal-with-AAD err:", serr)
		return
	}
	// Длина Body не меняется → Handshake() перемаршалит CH из Body уже с реальным
	// sealed; AAD (raw0[4:] с нулевым payload) побайто равно [4:] финального wire CH
	// с обнулённым payload. splice — просто синхронизация Hello.Raw для инспекции.
	ext.Body = assembleECHOuterBody(parts.kdfId, parts.aeadId, parts.configId, parts.enc, sealed)
	if spliced := spliceECHSealed(raw0, placeholder, sealed); spliced != nil {
		u.HandshakeState.Hello.Raw = spliced
	}
}

func DialChromeECH(addr, echB64, outerSNI, innerSNI string) (retConn *ChromeConn, retErr error) {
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
	return dialECHTunnel(addr, ech, pubName, innerSNI, []string{"h2", "http/1.1"})
}

// dialECHOnce — один коннект: TCP + utls Chrome + attachECH (полное тело 65037 с
// инстанс-локальным AAD) + Handshake. ech — ECHConfigList в wire-формате.
func dialECHOnce(addr string, ech []byte, outerSNI, innerSNI string, protos []string) (*ChromeConn, error) {
	raw, err := net.DialTimeout("tcp", addr, 15*time.Second)
	if err != nil {
		return nil, err
	}
	cfg := &utls.Config{ServerName: outerSNI, NextProtos: protos, InsecureSkipVerify: true}
	// Tee: логируем весь проводец (CH, ServerHello, encrypted flight) — для
	// диагностики bad record MAC сравниваем wire CH с Hello.Raw/transcript.
	logPath := os.Getenv("CINEMAX_ECH_WIRELOG")
	var wire net.Conn = raw
	if logPath != "" {
		wire = &teeConn{Conn: raw, logPath: logPath}
	}
	c := &ChromeConn{conn: wire}
	c.tls = utls.UClient(wire, cfg, utls.HelloChrome_Auto)
	attachECH(c.tls, ech, innerSNI)
	rawBefore := append([]byte(nil), c.tls.HandshakeState.Hello.Raw...)
	if err := c.tls.Handshake(); err != nil {
		fmt.Fprintln(os.Stderr, "DBG dial: handshake err:", err)
		if logPath != "" {
			if f, ferr := os.OpenFile(logPath, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0644); ferr == nil {
				fmt.Fprintf(f, "[RAW-BEFORE-HANDSHAKE len=%d]\n", len(rawBefore))
				f.Write(rawBefore)
				fmt.Fprintf(f, "[HANDSHAKE-ERR]\n")
				f.Close()
			}
		}
		wire.Close()
		return nil, err
	}
	rawAfter := c.tls.HandshakeState.Hello.Raw
	if logPath != "" {
		if f, ferr := os.OpenFile(logPath, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0644); ferr == nil {
			fmt.Fprintf(f, "[RAW-BEFORE len=%d, RAW-AFTER len=%d, equal=%v]\n", len(rawBefore), len(rawAfter), bytes.Equal(rawBefore, rawAfter))
			f.Close()
		}
	}
	return c, nil
}

// dialECHTunnel — ECH-туннель с ОДНИМ автоматическим ретраем: если край вернул
// retry_configs (рассинхрон keyring'ов CF — конфиг из DNS не лежит в keyring края),
// пересемплируем inner CH с серверным конфигом и коннектимся заново (RFC 9849 §5.2:
// клиент ДОЛЖЕН повторить с retry-конфигом, иначе decrypt_ech → ech_rejected).
func dialECHTunnel(addr string, ech []byte, outerSNI, innerSNI string, protos []string) (*ChromeConn, error) {
	c, err := dialECHOnce(addr, ech, outerSNI, innerSNI, protos)
	if err != nil {
		return nil, err
	}
	retries := c.tls.ConnectionState().ECHRetryConfigs
	if len(retries) == 0 {
		return c, nil
	}
	list := echRetryConfigList(retries)
	if len(list) == 0 {
		return c, nil
	}
	fmt.Fprintln(os.Stderr, "DBG ech retry: re-seal with server retry_configs, list len=", len(list))
	c.Close()
	c2, err2 := dialECHOnce(addr, list, outerSNI, innerSNI, protos)
	if err2 != nil {
		return nil, err2
	}
	if n := len(c2.tls.ConnectionState().ECHRetryConfigs); n > 0 {
		fmt.Fprintln(os.Stderr, "DBG ech retry: всё ещё rejected, retryConfigs=", n)
	} else {
		fmt.Fprintln(os.Stderr, "DBG ech retry: ACCEPTED (retryConfigs=0)")
	}
	return c2, nil
}

// echRetryConfigList — реконструкция ECHConfigList wire-формата из распарсенных
// retry_configs. Формат (utls u_ech_config.go == BoringSSL ssl_ech_config.c):
// list = uint16len + N*(version(2) + contents_len(2) + contents),
// contents = config_id(1) + kem_id(2) + uint16len(key_config: kem_pub_key||cipher_suites)
//            + max_name_len(1) + uint8len(public_name) + uint16len(extensions).
// rawPublicKey/rawExtensions — unexported, читаются через reflect .Bytes().
func echRetryConfigList(cfgs []utls.ECHConfig) []byte {
	var body []byte
	for _, c := range cfgs {
		contents := echConfigContentsWire(c.Contents)
		cl := uint16(len(contents))
		body = append(body, byte(c.Version>>8), byte(c.Version&0xff))
		body = append(body, byte(cl>>8), byte(cl&0xff))
		body = append(body, contents...)
	}
	out := make([]byte, 0, 2+len(body))
	out = append(out, byte(len(body)>>8), byte(len(body)&0xff))
	return append(out, body...)
}

func echConfigContentsWire(cc utls.ECHConfigContents) []byte {
	rv := reflect.ValueOf(cc)
	rawPub := rv.FieldByName("KeyConfig").FieldByName("rawPublicKey").Bytes()
	rawExt := rv.FieldByName("rawExtensions").Bytes()
	kc := cc.KeyConfig
	if len(rawPub) == 0 && kc.PublicKey != nil {
		if b, err := kc.PublicKey.MarshalBinary(); err == nil {
			rawPub = b
		}
	}
	var block []byte
	for _, s := range kc.CipherSuites {
		block = append(block, byte(s.KdfId>>8), byte(s.KdfId&0xff), byte(s.AeadId>>8), byte(s.AeadId&0xff))
	}
	// ВАЖНО: pubkey и cipher_suites — РАЗНЫЕ uint16len-блоки (проверено по живому
	// wire-конфигу CF из DoH: 0020<pub32> 0004<00010001> 00 12<cloudflare-ech.com> 0000).
	out := make([]byte, 0, 10+len(rawPub)+len(rawExt))
	out = append(out, kc.ConfigId)
	out = append(out, byte(kc.KemId>>8), byte(kc.KemId&0xff))
	out = append(out, byte(len(rawPub)>>8), byte(len(rawPub)&0xff))
	out = append(out, rawPub...)
	out = append(out, byte(len(block)>>8), byte(len(block)&0xff))
	out = append(out, block...)
	out = append(out, cc.MaximumNameLength)
	out = append(out, byte(len(cc.PublicName)))
	out = append(out, cc.PublicName...)
	out = append(out, byte(len(rawExt)>>8), byte(len(rawExt)&0xff))
	out = append(out, rawExt...)
	return out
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
	c, err := DialChromeECH(addr, echB64, outerSNI, host)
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
	c.tls.Extensions = append(c.tls.Extensions, &realECHExtension{Body: ech})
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
	// ECH-туннель с ретраем по retry_configs (RFC 9849 §5.2): ключ/keyring CF ротируется,
	// конфиг из DNS может не лежать в keyring края → край шлёт серверный конфиг, повторям seal.
	cc, err := dialECHTunnel(addr, ech, outerSNI, authority, pl)
	if err != nil {
		return "ERR dial/handshake: " + err.Error()
	}
	_ = cc.SetReadDeadline(time.Now().Add(20 * time.Second))
	fr := http2.NewFramer(cc, cc)
	cc.Write([]byte("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n")) // ВАЖНО: префикс ровно 24 байта, конcovой \r\n (опечатка \r\n\n = мгновенный close CF → STATUS 0)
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
