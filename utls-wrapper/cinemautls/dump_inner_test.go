package cinemautls

import (
	"encoding/base64"
	"net"
	"testing"

	utls "github.com/refraction-networking/utls"
)

func TestDumpInnerBytes(t *testing.T) {
	b, err := marshalInnerClientHello("filmix.biz", 32)
	if err != nil {
		t.Fatalf("err: %v", err)
	}
	t.Logf("len=%d", len(b))
	sidLen := int(b[34])
	t.Logf("version=% x sid_len=%d", b[:2], sidLen)
	count := walkExt(t, b[73:], "inner")
	t.Logf("0xfe0d count=%d", count)
}

func TestDumpOuterWire(t *testing.T) {
	echB64 := "AEX+DQBBGQAgACDNV3u3u5jILB88F292m7tP2PUxA4ULTS5f3UVBzbl1ZAAEAAEAAQASY2xvdWRmbGFyZS1lY2guY29tAAA="
	ech, err := base64.StdEncoding.DecodeString(echB64)
	if err != nil {
		t.Fatal(err)
	}
	r, w := net.Pipe()
	defer r.Close()
	defer w.Close()
	u := utls.UClient(w, &utls.Config{
		ServerName:         "cloudflare-ech.com",
		NextProtos:         []string{"h2", "http/1.1"},
		InsecureSkipVerify: true,
	}, utls.HelloChrome_Auto)
	attachECH(u, ech, "filmix.biz")
	raw := u.HandshakeState.Hello.Raw
	if raw == nil {
		t.Fatal("nil raw")
	}
	t.Logf("outer raw len=%d", len(raw))
	sidLen := int(raw[4+34])
	t.Logf("sid_len=%d", sidLen)
	// extensions offset (с учётом 4-байтного handshake-заголовка): 4+35+sidLen+2+ciphers+1+comp+2
	off := 4 + 35 + sidLen
	csLen := int(raw[off])<<8 | int(raw[off+1])
	off += 2 + csLen
	off += 1 + int(raw[off])
	extLen := int(raw[off])<<8 | int(raw[off+1])
	count := walkExt(t, raw[off+2:off+2+extLen], "outer")
	t.Logf("0xfe0d count=%d", count)
}

// walkExt обходит список расширений, печатает 0xfe0d-вхождения, возвращает их число.
func walkExt(t *testing.T, b []byte, tag string) int {
	count := 0
	off := 0
	for off+4 <= len(b) {
		et := int(b[off])<<8 | int(b[off+1])
		sel := int(b[off+2])<<8 | int(b[off+3])
		if off+4+sel > len(b) {
			t.Logf("%s: обрезанное расширение %#x", tag, et)
			break
		}
		if et == 0xfe0d {
			count++
			body := b[off+4 : off+4+sel]
			tail := body
			if len(tail) > 24 {
				tail = tail[:24]
			}
			t.Logf("%s: ECH len=%d body[:24]=% x", tag, sel, tail)
		}
		off += 4 + sel
	}
	if off != len(b) {
		t.Logf("%s: хвост ext-блока: %d байт (% x)", tag, len(b)-off, b[off:min(off+8, len(b))])
	}
	return count
}
