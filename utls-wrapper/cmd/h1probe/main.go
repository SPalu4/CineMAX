package main

import (
	"fmt"
	"strings"

	"github.com/rezkatv/cinemax/utls-wrapper/cinemautls"
)

func main() {
	for _, host := range []string{"filmix.biz"} {
		ip := cinemautls.ResolveHost(host)
		if ip == "" || strings.HasPrefix(ip, "ERR") {
			fmt.Println("==", host, "resolve ERR:", ip)
			continue
		}
		f := cinemautls.FetchECH(host)
		fmt.Println("==", host, ip, "ECH:", f[:min(40, len(f))], "...")
		parts := strings.SplitN(f, ",", 2)
		b64 := parts[0]
		outer := "cloudflare-ech.com"
		if len(parts) == 2 && parts[1] != "" {
			outer = parts[1]
		}
		addr := strings.TrimSpace(strings.Split(ip, ",")[0]) + ":443"
		fmt.Println("  h1(FetchH1) :", strings.ReplaceAll(cinemautls.FetchH1(addr, b64, outer, host, "/"), "\n", " | "))
		fmt.Println("  h1proto(1.1):", strings.ReplaceAll(cinemautls.FetchH1Proto(addr, b64, outer, host, "/", "http/1.1"), "\n", " | "))
		fmt.Println("  h2 default  :", strings.ReplaceAll(cinemautls.FetchH1Proto(addr, b64, outer, host, "/", "h2,http/1.1"), "\n", " | "))
	}
}

func min(a, b int) int { if a < b { return a }; return b }
