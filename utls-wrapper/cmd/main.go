package main

import (
    "bytes"
    "encoding/base64"
    "fmt"
    "strings"
    "time"

    http2 "golang.org/x/net/http2"
    hpack "golang.org/x/net/http2/hpack"

    "github.com/rezkatv/cinemax/utls-wrapper/cinemautls"
)

func h2req(cc *cinemautls.ChromeConn, authority, path string) (int, string) {
    _ = cc.SetReadDeadline(time.Now().Add(10 * time.Second))
    fr := http2.NewFramer(cc, cc)
    cc.Write([]byte("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"))
    fr.WriteSettings()
    var hdr bytes.Buffer
    enc := hpack.NewEncoder(&hdr)
    enc.WriteField(hpack.HeaderField{Name: ":method", Value: "GET"})
    enc.WriteField(hpack.HeaderField{Name: ":scheme", Value: "https"})
    enc.WriteField(hpack.HeaderField{Name: ":authority", Value: authority})
    enc.WriteField(hpack.HeaderField{Name: ":path", Value: path})
    enc.WriteField(hpack.HeaderField{Name: "user-agent", Value: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/126.0.0.0"})
    enc.WriteField(hpack.HeaderField{Name: "accept", Value: "text/html,application/xhtml+xml"})
    enc.WriteField(hpack.HeaderField{Name: "accept-language", Value: "ru-RU,ru;q=0.9"})
    fr.WriteHeaders(http2.HeadersFrameParam{StreamID: 1, BlockFragment: hdr.Bytes(), EndStream: true, EndHeaders: true})
    var body bytes.Buffer
    status := 0
    var dec hpack.Decoder
    for {
        f, err := fr.ReadFrame()
        if err != nil { break }
        fmt.Printf("FRAME %T sid=%d len=%d\n", f, f.Header().StreamID, f.Header().Length)
        switch frx := f.(type) {
        case *http2.DataFrame:
            body.Write(frx.Data())
            if frx.StreamID == 1 && frx.Length == 0 { goto done }
        case *http2.HeadersFrame:
            block := append([]byte(nil), frx.HeaderBlockFragment()...)
            fmt.Printf("CASE HEADERS blocklen=%d hex=%x\n", len(block), block[:min(20,len(block))])
            endHeaders := frx.Flags.Has(http2.FlagHeadersEndHeaders)
            for !endHeaders {
                nf, err := fr.ReadFrame()
                if err != nil { break }
                cf, ok := nf.(*http2.ContinuationFrame)
                if !ok { continue }
                block = append(block, cf.HeaderBlockFragment()...)
                endHeaders = cf.Flags.Has(http2.FlagHeadersEndHeaders)
            }
            if hf, err := dec.DecodeFull(block); err == nil {
                for _, h := range hf {
                    fmt.Printf("    hdr %s: %s\n", h.Name, h.Value)
                    if h.Name == ":status" { fmt.Sscanf(h.Value, "%d", &status) }
                }
            } else {
                fmt.Println("    hdr decode err:", err)
            }
        case *http2.GoAwayFrame:
        }
    }
done:
    b := body.String()
    if len(b) > 60 { b = b[:60] }
    return status, fmt.Sprintf("len=%d %q", body.Len(), b)
}

func main() {
    // КЛЮЧЕВОЙ ТЕСТ: SNI=cloudflare.com (TSPU пропускает) + authority=filmix.gg
    tests := []struct{ sni, ip, auth string; useECH bool }{
        {"ECH outer=ech.com ip=biz-edge auth=biz", "104.21.14.79", "filmix.biz", true},
        {"ECH outer=ech.com ip=gg-edge auth=gg", "104.26.6.102", "filmix.gg", true},
        {"ECH outer=ech.com ip=gg-edge auth=biz", "104.26.6.102", "filmix.biz", true},
    }
    for _, t := range tests {
        var cc *cinemautls.ChromeConn
        var err error
        if t.useECH {
            echStr := cinemautls.FetchECH("filmix.biz")
            b64 := echStr
            if i := strings.Index(echStr, ","); i > 0 { b64 = echStr[:i] }
            ech, _ := base64.StdEncoding.DecodeString(b64)
            cc, err = cinemautls.DialChromeECH2(t.ip+":443", ech, "cloudflare-ech.com")
        } else {
            cc, err = cinemautls.DialChrome(t.ip+":443", t.sni)
        }
        if err != nil { fmt.Println(t, "dial FAIL:", err); continue }
        st, info := h2req(cc, t.auth, "/film/boevik/")
        fmt.Printf("sni=%-16s ip=%-15s auth=%-11s status=%d %s\n", t.sni, t.ip, t.auth, st, info)
        cc.Close()
    }
}
