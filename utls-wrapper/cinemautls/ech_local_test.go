package cinemautls

// Локальные проверки ECH-туннеля (go test ./cinemautls -run TestECH).
// 1) TestECHSameInstanceStable — повторный marshal того же инстанса меняет ТОЛЬКО sealed-регион
//    (основа валидности AAD=Raw[4:] из первого build).
// 2) TestECHWireAADConsistency — wire-байты Handshake() содержат наше расширение (65037)
//    с реальным sealed; AAD (raw0[4:] с обнулённым sealed) == wire[4:] с обнулённым sealed.
// 3) TestECHEndToEndFilmix — DoH → ECHConfigList → seal → dial CF-edge → h2 GET filmix.biz.

import (
	"bytes"
	"os"
	"encoding/base64"
	"encoding/binary"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/cloudflare/circl/hpke"

	utls "github.com/refraction-networking/utls"
)

func fetchECHConfigB64(t *testing.T) []byte {
	t.Helper()
	fetch := FetchECH("filmix.biz")
	if strings.HasPrefix(fetch, "ERR") {
		t.Skipf("DoH недоступен: %s", fetch)
	}
	b64 := strings.TrimSpace(strings.SplitN(fetch, ",", 2)[0])
	ech, err := base64.StdEncoding.DecodeString(b64)
	if err != nil || len(ech) == 0 {
		t.Skipf("b64: %v", err)
	}
	return ech
}

func newPipeClient(t *testing.T) (*utls.UConn, func()) {
	t.Helper()
	r, w := net.Pipe()
	u := utls.UClient(w, &utls.Config{
		ServerName:         "cloudflare-ech.com",
		NextProtos:         []string{"h2", "http/1.1"},
		InsecureSkipVerify: true,
	}, utls.HelloChrome_Auto)
	return u, func() { r.Close(); w.Close() }
}

// TestECHSameInstanceStable — append ПОСЛЕ первого build (иначе ApplyPreset затирает),
// затем смена Body той же длины и повторный build: wire меняется только в sealed-регионе.
func TestECHSameInstanceStable(t *testing.T) {
	u, closeFn := newPipeClient(t)
	defer closeFn()
	if err := u.BuildHandshakeStateWithoutSession(); err != nil {
		t.Fatalf("build1: %v", err)
	}
	if len(u.Extensions) == 0 {
		t.Fatal("пресет не загрузил расширения — тест невалиден")
	}
	ext := &utls.UtlsGREASEExtension{Value: 0xfe0d, Body: assembleECHOuterBody(33, 1, 0xAB, []byte{1, 2, 3, 4, 5, 61}, make([]byte, 220))}
	u.Extensions = append(u.Extensions, ext)
	if err := u.BuildHandshakeStateWithoutSession(); err != nil {
		t.Fatalf("build2: %v", err)
	}
	raw2 := append([]byte(nil), u.HandshakeState.Hello.Raw...)
	if !bytes.Contains(raw2, ext.Body) {
		t.Fatal("расширение НЕ в Raw после build2 — append после build не сработал")
	}
	// имитация attachECH: подмена Body (тот же размер) → build3 (как Handshake())
	ext.Body = assembleECHOuterBody(33, 1, 0xAB, []byte{1, 2, 3, 4, 5, 61}, bytes.Repeat([]byte{0xEE}, 220))
	if err := u.BuildHandshakeStateWithoutSession(); err != nil {
		t.Fatalf("build3: %v", err)
	}
	raw3 := u.HandshakeState.Hello.Raw
	if len(raw2) != len(raw3) {
		t.Fatalf("длина изменилась: %d vs %d", len(raw2), len(raw3))
	}
	diff := 0
	for i := range raw2 {
		if raw2[i] != raw3[i] {
			diff++
		}
	}
	t.Logf("raw len=%d, отличающихся байт=%d (ожидаем ≤220 = только sealed)", len(raw3), diff)
	if diff == 0 {
		t.Fatal("Handshake()-marshal НЕ использовал обновлённый ext.Body")
	}
	if diff > 220 {
		t.Fatalf("изменилось %d байт — GREASE/поля пересэмплируются, AAD невалиден", diff)
	}
	if !bytes.Contains(raw3, ext.Body) {
		t.Fatal("новый Body не в Raw build3")
	}
}

// TestECHWireAADConsistency — ручной прогон attachECH на локальном listener:
// проверяем, что wire-CH содержит 65037 + реальный sealed, и AAD из raw0 совпадает
// с wire[4:] при обнулении sealed-региона.
func TestECHWireAADConsistency(t *testing.T) {
	ech := fetchECHConfigB64(t)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	capturedCh := make(chan []byte, 1)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			capturedCh <- nil
			return
		}
		defer conn.Close()
		_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
		var all []byte
		buf := make([]byte, 4096)
		for len(all) < 4096 {
			n, err := conn.Read(buf)
			if n > 0 {
				all = append(all, buf[:n]...)
			}
			if err != nil || len(all) > 1400 {
				break
			}
		}
		capturedCh <- all
	}()
	conn, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	u := utls.UClient(conn, &utls.Config{
		ServerName:         "cloudflare-ech.com",
		NextProtos:         []string{"h2", "http/1.1"},
		InsecureSkipVerify: true,
	}, utls.HelloChrome_Auto)
	// ручной прогон attachECH (чтобы достать raw0 для сверки AAD)
	if u.BuildHandshakeStateWithoutSession() != nil {
		t.Fatal("build1")
	}
	parts, err := sealECHParts(ech, "filmix.biz", nil)
	if err != nil {
		t.Fatalf("sealECHParts: %v", err)
	}
	placeholder := echPlaceholderBody(parts)
	ext := &utls.UtlsGREASEExtension{Value: 0xfe0d, Body: append(append([]byte{}, ech...), placeholder...)}
	u.Extensions = append(u.Extensions, ext)
	if u.BuildHandshakeStateWithoutSession() != nil {
		t.Fatal("build2")
	}
	raw0 := u.HandshakeState.Hello.Raw
	aad := raw0[4:]
	sealed, err := parts.sealer.Seal(parts.innerCH, aad)
	if err != nil {
		t.Fatalf("seal: %v", err)
	}
	ext.Body = append(append([]byte{}, ech...), assembleECHOuterBody(parts.kdfId, parts.aeadId, parts.configId, parts.enc, sealed)...)
	if spliced := spliceECHSealed(raw0, placeholder, sealed); spliced != nil {
		u.HandshakeState.Hello.Raw = spliced
	}
	_ = u.Handshake() // упадёт (нет сервера) — CH уже ушёл
	captured := <-capturedCh
	if captured == nil {
		t.Fatal("listener не принял соединение")
	}
	if len(captured) < 100 {
		t.Fatalf("wire слишком короткий: %d", len(captured))
	}
	t.Logf("wire captured len=%d, raw0 len=%d", len(captured), len(raw0))
	// captured = TLS record (5 байт: 16 03 03 len len) + handshake header (4: 01 00 xx xx) + CH body;
	// aad = raw0[4:] = только CH body → срезаем 9.
	wireBody := captured[9:]
	// 1) расширение на проводе
	idx := bytes.Index(wireBody, []byte{0xfe, 0x0d})
	if idx < 0 {
		t.Fatal("type 0xfe0d НЕ найден в wire — расширение не ушло!")
	}
	// 2) enc на проводе
	eIdx := bytes.Index(wireBody, parts.enc)
	if eIdx < 0 {
		t.Fatal("enc не найден в wire — CH без нашего sealed!")
	}
	// 3) AAD-совместимость: wire[4:] с обнулённым sealed == aad
	sealedOff := eIdx + len(parts.enc) + 2 // +2 = uint16 payload_len
	if sealedOff+len(sealed) <= len(wireBody) {
		zeroed := append([]byte(nil), wireBody...)
		for i := sealedOff; i < sealedOff+len(sealed); i++ {
			zeroed[i] = 0
		}
		if !bytes.Equal(zeroed, aad) {
			n := len(zeroed)
			if len(aad) < n {
				n = len(aad)
			}
			diff, firstDiff := 0, -1
			for i := 0; i < n; i++ {
				if zeroed[i] != aad[i] {
					diff++
					if firstDiff < 0 {
						firstDiff = i
					}
				}
			}
			t.Fatalf("AAD НЕ совпадает с wire (diff=%d, firstDiff=%d, lenZeroed=%d, lenAAD=%d)", diff, firstDiff, len(zeroed), len(aad))
		}
		t.Logf("AAD == wire[4:] (обнулён sealed): OK, wire len=%d", len(captured))
	} else {
		t.Logf("sealed-регион выходит за read-буфер (wire=%d, off=%d) — структурная проверкаenc OK", len(wireBody), sealedOff)
	}
}

// TestECHEndToEndFilmix — живой e2e через CF-edge.
func TestECHEndToEndFilmix(t *testing.T) {
	fetch := FetchECH("filmix.biz")
	t.Logf("FetchECH => %.120s", fetch)
	if strings.HasPrefix(fetch, "ERR") {
		t.Skipf("DoH недоступен: %s", fetch)
	}
	parts := strings.SplitN(fetch, ",", 2)
	b64 := strings.TrimSpace(parts[0])
	pubName := ""
	if len(parts) > 1 {
		pubName = strings.TrimSpace(parts[1])
	}
	addr := "104.21.14.79:443"
	if ips := ResolveViaDoH("filmix.biz"); ips != "" {
		addr = strings.SplitN(ips, ",", 2)[0] + ":443"
	}
	t.Logf("addr=%s pubName=%s", addr, pubName)
	out := FetchH2Page(addr, b64, pubName, "filmix.biz", "/", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
	t.Logf("FetchH2Page =>\n%.400s", out)
	if strings.HasPrefix(out, "ERR") {
		if c, derr := DialChromeECH(addr, b64, pubName, "filmix.biz"); derr == nil {
			cs := c.tls.ConnectionState()
			t.Logf("dial OK; retryConfigs=%d", len(cs.ECHRetryConfigs))
			for i := range cs.ECHRetryConfigs {
				t.Logf("  retry[%d]: %+v", i, cs.ECHRetryConfigs[i])
			}
			c.Close()
		} else {
			t.Logf("diag dial: %v", derr)
		}
	}
	if strings.HasPrefix(out, "ERR") || strings.HasPrefix(out, "STATUS 0") {
		t.Fatalf("туннель не ответил: %.200s", out)
	}
	if !strings.Contains(out, ":status:") {
		t.Fatalf("нет :status: — %.200s", out)
	}
	// Диагностика: принят ли ECH (retryConfigs==0) или отклонён.
	if c, derr := DialChromeECH(addr, b64, pubName, "filmix.biz"); derr == nil {
		cs := c.tls.ConnectionState()
		t.Logf("ECH dial OK; retryConfigs=%d alpn=%q sni=%q", len(cs.ECHRetryConfigs), cs.NegotiatedProtocol, cs.ServerName)
		for i := range cs.ECHRetryConfigs {
			t.Logf("  retry[%d]: %+v", i, cs.ECHRetryConfigs[i])
		}
		c.Close()
	} else {
		t.Logf("diag dial: %v", derr)
	}
}

// TestECHProductionWireAAD — ловит РЕАЛЬНЫЙ wire через production-путь attachECH
// (realECHExtension + GREASE-встраивание) на локальном слушателе и сверяет AAD,
// которым密封ился sealed, с wire-CH при обнулённом sealed-регионе. Если совпадает —
// AAD-конвенция верна и отказ CF вызван не AAD (тогда копаем inner-CH).
func TestECHProductionWireAAD(t *testing.T) {
	ech := fetchECHConfigB64(t)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	capturedCh := make(chan []byte, 1)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			capturedCh <- nil
			return
		}
		defer conn.Close()
		_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
		var all []byte
		buf := make([]byte, 8192)
		for len(all) < 8192 {
			n, err := conn.Read(buf)
			if n > 0 {
				all = append(all, buf[:n]...)
			}
			if err != nil || len(all) > 1400 {
				break
			}
		}
		capturedCh <- all
	}()
	conn, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	u := utls.UClient(conn, &utls.Config{
		ServerName:         "cloudflare-ech.com",
		NextProtos:         []string{"h2", "http/1.1"},
		InsecureSkipVerify: true,
	}, utls.HelloChrome_Auto)
	attachECH(u, ech, "filmix.biz") // production-путь
	_ = u.Handshake()               // упадёт (нет сервера) — CH уже ушёл
	captured := <-capturedCh
	if captured == nil || len(captured) < 100 {
		t.Fatalf("capture не удался: %v len=%d", captured == nil, len(captured))
	}
	aad := dbgLastAttachAAD
	if aad == nil {
		t.Fatal("attachECH не записал AAD (fallback-путь?)")
	}
	// captured = TLS record (5 байт) + handshake header (4) + CH body; aad = CH body.
	wireBody := captured[9:]
	idx := bytes.Index(wireBody, []byte{0xfe, 0x0d})
	if idx < 0 {
		t.Fatal("0xfe0d не найден на wire")
	}
	bodyOff := idx + 4 // type(2)+len(2) пропущены
	if bodyOff+8 > len(wireBody) {
		t.Fatal("wire слишком короткий для ECH-тела")
	}
	encLen := int(wireBody[bodyOff+6])<<8 | int(wireBody[bodyOff+7])
	payLenOff := bodyOff + 8 + encLen
	if payLenOff+2 > len(wireBody) {
		t.Fatalf("payLen вне буфера: off=%d len=%d", payLenOff, len(wireBody))
	}
	payLen := int(wireBody[payLenOff])<<8 | int(wireBody[payLenOff+1])
	sealedOff := payLenOff + 2
	if sealedOff+payLen > len(wireBody) {
		t.Logf("sealed-регион вне read-буфера (wire=%d, off=%d, payLen=%d) — сравнение по доступным байтам", len(wireBody), sealedOff, payLen)
	}
	zeroed := append([]byte(nil), wireBody...)
	end := sealedOff + payLen
	if end > len(zeroed) {
		end = len(zeroed)
	}
	for i := sealedOff; i < end; i++ {
		zeroed[i] = 0
	}
	n := len(aad)
	if len(zeroed) < n {
		n = len(zeroed)
	}
	diff, firstDiff := 0, -1
	for i := 0; i < n; i++ {
		if zeroed[i] != aad[i] {
			diff++
			if firstDiff < 0 {
				firstDiff = i
			}
		}
	}
	t.Logf("wire=%d aad=%d zeroed=%d payLen=%d sealedOff=%d", len(wireBody), len(aad), len(zeroed), payLen, sealedOff)
	if diff != 0 || len(aad) != len(zeroed) {
		t.Fatalf("AAD НЕ совпадает с wire (diff=%d, firstDiff=%d, lenAAD=%d, lenZeroed=%d)", diff, firstDiff, len(aad), len(zeroed))
	}
	t.Logf("AAD == production wire[4:] (обнулён sealed): OK")
}

// TestECHDumpInner — дамп inner-CH (EncodedClientHelloInner) в файл для разбора.
func TestECHDumpInner(t *testing.T) {
	ech := fetchECHConfigB64(t)
	parts, err := sealECHParts(ech, "filmix.biz", nil)
	if err != nil {
		t.Fatalf("sealECHParts: %v", err)
	}
	if err := os.WriteFile(`I:\AI_Projects\TV_Stick\inner_ch.bin`, parts.innerCH, 0644); err != nil {
		t.Fatal(err)
	}
	t.Logf("innerCH len=%d dumped", len(parts.innerCH))
}


// TestECHRetryReconstruction — реконструкция echRetryConfigList из распарсенных
// retry_configs должна быть БАЙТ-В-БАЙТ идентична исходному ECHConfigList (проверено
// на живом wire-конфиге CF из DoH: cid=134, kem=0x20, suites=0001/0001, name=18B, ext=пусто).
func TestECHRetryReconstruction(t *testing.T) {
	live, err := base64.StdEncoding.DecodeString("AEX+DQBBhgAgACBTr+Y65OWG+arIoITyeO73cjTWVWiZIBYp5eeF2iaPUAAEAAEAAQASY2xvdWRmbGFyZS1lY2guY29tAAA=")
	if err != nil {
		t.Fatal(err)
	}
	cfgs, err := utls.UnmarshalECHConfigs(live)
	if err != nil {
		t.Fatalf("parse live: %v", err)
	}
	if len(cfgs) != 1 {
		t.Fatalf("configs=%d", len(cfgs))
	}
	got := echRetryConfigList(cfgs)
	if !bytes.Equal(got, live) {
		t.Fatalf("РЕКОНСТРУКЦИЯ != оригинал:\norig: %x\nrecon:%x", live, got)
	}
	t.Logf("реконструкция == живой wire CF (%d байт): OK", len(got))
	// round-trip: наш список должен обратно парситься в тот же cid/pubkey
	cfgs2, err := utls.UnmarshalECHConfigs(got)
	if err != nil || len(cfgs2) != 1 || cfgs2[0].Contents.KeyConfig.ConfigId != 134 {
		t.Fatalf("round-trip parse: %v n=%d", err, len(cfgs2))
	}
	t.Logf("round-trip parse: cid=%d OK", cfgs2[0].Contents.KeyConfig.ConfigId)
}


// TestECHVariantSweep — после ретрая по retry_configs проверяем, какой вариант
// inner-CH край принимает (retryConfigs==0 => decrypt_ech прошёл, inner валиден).
func TestECHVariantSweep(t *testing.T) {
	fetch := FetchECH("filmix.biz")
	if strings.HasPrefix(fetch, "ERR") {
		t.Skipf("DoH недоступен: %s", fetch)
	}
	b64 := strings.TrimSpace(strings.SplitN(fetch, ",", 2)[0])
	addr := "104.21.14.79:443"
	if ips := ResolveViaDoH("filmix.biz"); ips != "" {
		addr = strings.SplitN(ips, ",", 2)[0] + ":443"
	}
	orig := innerVariant
	defer func() { innerVariant = orig }()
	for _, v := range []int{0, 1, 2, 3, 4, 5} {
		innerVariant = v
		c, err := DialChromeECH(addr, b64, "cloudflare-ech.com", "filmix.biz")
		if err != nil {
			t.Logf("variant %d: dial err: %v", v, err)
			continue
		}
		n := len(c.tls.ConnectionState().ECHRetryConfigs)
		t.Logf("variant %d: retryConfigs=%d alpn=%q", v, n, c.tls.ConnectionState().NegotiatedProtocol)
		c.Close()
	}
}


// TestECHLocalVerifier — синтетический full-chain repro серверной логики BoringSSL:
// своя keypair → ECHConfigList байт-в-байт как у CF (kem 0x20, suites 0001/0001,
// name=cloudflare-ech.com, max_name_len=0) → production-путь attachECH → parse outer CH
// → HPKE open через circl Receiver (та же математика, что EVP_HPKE_CTX_open) с
// info="tls ech\0"+raw config и AAD=raw0[4:] → проверки inner (sid=0, ECH{01}, SV, padding).
// Зелёный тест = seal/info/AAD/assembly spec-совместимы на уровне байт.
func TestECHLocalVerifier(t *testing.T) {
	scheme := hpke.KEM(uint16(hpke.KEM_X25519_HKDF_SHA256)).Scheme()
	pkR, skR, err := scheme.GenerateKeyPair()
	if err != nil {
		t.Fatal(err)
	}
	// Синтетический ECHConfigList: идентичен живому CF-конфигу (71 байт), pub — наша keypair.
	pub, err := pkR.MarshalBinary()
	if err != nil {
		t.Fatal(err)
	}
	if len(pub) != 32 {
		t.Fatalf("pub len=%d", len(pub))
	}
	contents := []byte{0x86, 0x00, 0x20, 0x00, 0x20}
	contents = append(contents, pub...)
	contents = append(contents, 0x00, 0x04, 0x00, 0x01, 0x00, 0x01) // suites (HKDF-SHA256, AES-128-GCM)
	contents = append(contents, 0x00)                                 // maximum_name_length
	contents = append(contents, 0x12)
	contents = append(contents, []byte("cloudflare-ech.com")...)
	contents = append(contents, 0x00, 0x00) // extensions: пусто
	synth := []byte{0x00, 0x45, 0xfe, 0x0d, 0x00, 0x41}
	synth = append(synth, contents...)
	if len(synth) != 71 {
		t.Fatalf("synth len=%d", len(synth))
	}
	r, w := net.Pipe()
	defer r.Close()
	defer w.Close()
	cfg := &utls.Config{ServerName: "cloudflare-ech.com", NextProtos: []string{"h2", "http/1.1"}, InsecureSkipVerify: true}
	uc := utls.UClient(r, cfg, utls.HelloChrome_Auto)
	attachECH(uc, synth, "filmix.biz")
	raw0 := dbgLastAttachRaw0
	aad := dbgLastAttachAAD
	finalRaw := uc.HandshakeState.Hello.Raw
	if len(finalRaw) != len(raw0) {
		t.Fatalf("splice изменил длину: %d vs %d", len(finalRaw), len(raw0))
	}
	spliced := !bytes.Equal(finalRaw, raw0)
	t.Logf("splice подставил реальный sealed: %v", spliced)
	if !spliced {
		t.Fatal("payload на wires = нулевой плейсхолдер — splice не сработал")
	}
	body := finalRaw[4:] // payload — реальный sealed; AAD — нулевая версия (aad)
	// --- parse CH content
	o := 2 + 32
	sidLen := int(body[o]); o++
	o += sidLen
	csLen := int(binary.BigEndian.Uint16(body[o:])); o += 2 + csLen
	compLen := int(body[o]); o++
	o += compLen
	extsLen := int(binary.BigEndian.Uint16(body[o:])); o += 2
	extsEnd := o + extsLen
	var echBody []byte
	for o < extsEnd {
		et := binary.BigEndian.Uint16(body[o:])
		el := int(binary.BigEndian.Uint16(body[o+2:]))
		o += 4
		if et == 0xfe0d {
			echBody = body[o : o+el]
		}
		o += el
	}
	if len(echBody) == 0 {
		t.Fatal("ECH-расширение не найдено в outer CH")
	}
	t.Logf("echBody len=%d head=%x", len(echBody), echBody[:min(24, len(echBody))])
	// --- EncryptedClientHello: ch_type(1) kdf(2) aead(2) cid(1) enc u16len payload u16len
	eo := 0
	if echBody[eo] != 0 {
		t.Fatalf("ch_type=%d, ожидался 0", echBody[eo])
	}
	kdf := binary.BigEndian.Uint16(echBody[eo+1 : eo+3])
	aeadID := binary.BigEndian.Uint16(echBody[eo+3 : eo+5])
	cid := echBody[eo+5]
	eo += 6
	encLen := int(binary.BigEndian.Uint16(echBody[eo:])); eo += 2
	enc := echBody[eo : eo+encLen]; eo += encLen
	payLen := int(binary.BigEndian.Uint16(echBody[eo:])); eo += 2
	payload := echBody[eo : eo+payLen]
	eo += payLen
	if eo != len(echBody) {
		t.Fatalf("sealed-структура: хвост %d байт (eo=%d kdf=%#04x aead=%#04x cid=%d encLen=%d payLen=%d)",
			len(echBody)-eo, eo, kdf, aeadID, cid, encLen, payLen)
	}
	t.Logf("sealed: kdf=%#04x aead=%#04x cid=%d enc=%dB payload=%dB", kdf, aeadID, cid, len(enc), len(payload))
	if cid != 0x86 {
		t.Fatalf("cid=%d в sealed, ожидался 0x86", cid)
	}
	// --- raw config из списка (версия+clen+contents = 69 байт)
	if binary.BigEndian.Uint16(synth[2:4]) != 0xfe0d {
		t.Fatal("version")
	}
	rawCfg := synth[2 : 6+int(binary.BigEndian.Uint16(synth[4:6]))]
	if len(rawCfg) != 69 {
		t.Fatalf("rawCfg len=%d", len(rawCfg))
	}
	// --- HPKE open: та же математика, что EVP_HPKE_CTX_open (info + AAD)
	info := append([]byte("tls ech\x00"), rawCfg...)
	suite := hpke.NewSuite(hpke.KEM(uint16(hpke.KEM_X25519_HKDF_SHA256)), hpke.KDF(kdf), hpke.AEAD(aeadID))
	recv, err := suite.NewReceiver(skR, info)
	if err != nil {
		t.Fatal(err)
	}
	opener, err := recv.Setup(enc)
	if err != nil {
		t.Fatal(err)
	}
	inner, err := opener.Open(payload, aad)
	if err != nil {
		t.Fatalf("HPKE OPEN FAILED: %v", err)
	}
	t.Logf("HPKE open OK: inner %d байт", len(inner))
	// --- padding: trailing zeros
	padStart := len(inner)
	for padStart > 0 && inner[padStart-1] == 0 {
		padStart--
	}
	t.Logf("padding: %d trailing zero bytes", len(inner)-padStart)
	// --- parse inner CH: version(2) random(32) sid u8+sid ciphers u16+cs comp u8+cs exts u16+exts
	io2 := 2 + 32
	isid := int(inner[io2]); io2++
	if isid != 0 {
		t.Fatalf("inner session_id_len=%d, BoringSSL требует 0", isid)
	}
	icsLen := int(binary.BigEndian.Uint16(inner[io2:])); io2 += 2 + icsLen
	icompLen := int(inner[io2]); io2++
	io2 += icompLen
	iextsLen := int(binary.BigEndian.Uint16(inner[io2:])); io2 += 2
	iextsEnd := io2 + iextsLen
	var hasECH01, hasSV, svLegacy bool
	var svList []uint16
	for io2 < iextsEnd {
		et := binary.BigEndian.Uint16(inner[io2:])
		el := int(binary.BigEndian.Uint16(inner[io2+2:]))
		eb := inner[io2+4 : io2+4+el]
		switch et {
		case 0xfe0d:
			hasECH01 = len(eb) == 1 && eb[0] == 1
		case 0x2b: // supported_versions
			n := int(eb[0])
			for k := 1; k <= n; k += 2 {
				v := binary.BigEndian.Uint16(eb[k : k+2])
				svList = append(svList, v)
				if v <= 0x0303 || v == 0xfeff || v == 0xfefd {
					svLegacy = true
				}
			}
			hasSV = true
		}
		io2 += 4 + el
	}
	t.Logf("inner exts: ECH{01}=%v supported_versions=%v %v legacy=%v", hasECH01, hasSV, svList, svLegacy)
	if !hasECH01 {
		t.Error("inner без ECH{01} — is_valid_client_hello_inner отвергнет")
	}
	if !hasSV || svLegacy {
		t.Error("supported_versions отсутствует или содержит legacy — отвергнет")
	}
	if len(inner) == padStart {
		t.Error("пустой inner")
	}
	t.Logf("ЛОКАЛЬНЫЙ ВЕРИФИКАТОР ПРОЙДЕН: seal/info/AAD/inner spec-совместимы")
}
