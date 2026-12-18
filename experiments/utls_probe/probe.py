# -*- coding: utf-8 -*-
"""Проба Cloudflare/HDrezka: одинаковый сценарий приложения при разных TLS-отпечатках.
Сценарий (как в RezkaApi.kt): GET / -> [anubis] -> POST /ajax/login/ -> GET карточка-проба -> POST get_cdn_series
Запуск: python probe.py
"""
import sys, os, json, time, ssl, gzip, zlib, hashlib, re as _re
import urllib.request, urllib.parse, http.cookiejar

def solve_anubis(html, base):
    m = _re.search(r'id="anubis_challenge" type="application/json">(.*?)</script>', html, _re.S)
    if not m: return None
    obj = json.loads(m.group(1))
    ch, rules = obj["challenge"], obj["rules"]
    rd, diff, cid = ch["randomData"], rules.get("difficulty", 2), ch["id"]
    target = "0" * diff
    nonce, h = 0, ""
    while True:
        h = hashlib.sha256((rd + str(nonce)).encode()).hexdigest()
        if h.startswith(target): break
        nonce += 1
        if nonce > 5_000_000: return None
    return (f"{base}/.within.website/x/cmd/anubis/api/pass-challenge?"
            f"id={urllib.parse.quote(cid)}&response={h}&nonce={nonce}"
            f"&redir={urllib.parse.quote(base + '/')}&elapsedTime=500")

def decode_body(resp_bytes, encoding):
    try:
        if encoding == "gzip": return gzip.decompress(resp_bytes).decode("utf-8", "ignore")
        if encoding == "br":
            try: return zlib.decompress(resp_bytes, 16+15).decode("utf-8", "ignore")
            except Exception: return resp_bytes.decode("utf-8", "ignore")
    except Exception: pass
    return resp_bytes.decode("utf-8", "ignore")

HERE = os.path.dirname(os.path.abspath(__file__))
PYLIBS = os.path.abspath(os.path.join(HERE, "..", "..", "..", "tools", "pylibs"))
sys.path.insert(0, PYLIBS)
import tls_client

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
MIRROR = "https://hdrezka.me"
PROBE_PATH = "/animation/adventures/88265-dorohedoro-tv-2-2026.html"
LOGIN, PASSWORD = "palu4@mail.ru", "Mtv2026@Rezka"
MOVIE_ID, TID = 91318, 672  # Рокки Это Я

def describe(tag, status, body):
    b = body or ""
    info = {
        "status": status, "len": len(b),
        "anubis": "anubis_challenge" in b,
        "wall_premium": ("HDrezka Premium" in b) or (19000 < len(b) < 24000),
        "initCDN": "initCDN" in b,
        "head": b[:100].replace("\n", " "),
    }
    return info

def report(variant, steps, results):
    print(f"\n===== {variant} =====")
    for s in steps:
        r = results.get(s)
        if r is None:
            print(f"  {s}: ВЫПОЛНИТЬ НЕ УДАЛОСЬ")
        else:
            print(f"  {s}: status={r['status']} len={r['len']} anubis={r['anubis']} wall={r['wall_premium']} initCDN={r['initCDN']}")
            if r.get("extra"): print(f"        {r['extra'][:220]}")

# ---------- Вариант 1: python/urllib (OpenSSL-отпечаток, куки через cookiejar) ----------
def run_python():
    cj = http.cookiejar.CookieJar()
    op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
    op.addheaders = [("User-Agent", UA), ("Accept-Encoding", "identity")]
    results = {}
    try:
        resp = op.open(MIRROR + "/", timeout=20)
        body = decode_body(resp.read(), resp.headers.get("Content-Encoding", ""))
        results["home"] = describe("home", resp.status, body)
        if results["home"]["anubis"]:
            url = solve_anubis(body, MIRROR)
            try:
                r2 = op.open(url, timeout=20)
                body2 = decode_body(r2.read(), r2.headers.get("Content-Encoding", ""))
                results["anubis_solve"] = {"status": r2.status, "len": len(body2), "anubis": "anubis_challenge" in body2, "wall_premium": False, "initCDN": False, "head": body2[:80]}
                resp = op.open(MIRROR + "/", timeout=20)
                body = decode_body(resp.read(), resp.headers.get("Content-Encoding", ""))
                results["home2"] = describe("home2", resp.status, body)
            except Exception as e:
                results["anubis_solve"] = {"status": f"ERR {type(e).__name__}: {e}", "len": 0, "anubis": False, "wall_premium": False, "initCDN": False, "head": ""}
    except Exception as e:
        results["home"] = {"status": f"ERR {type(e).__name__}: {e}", "len": 0, "anubis": False, "wall_premium": False, "initCDN": False, "head": ""}
    try:
        data = urllib.parse.urlencode({"login_name": LOGIN, "login_password": PASSWORD, "login_not_save": ""}).encode()
        req = urllib.request.Request(MIRROR + "/ajax/login/", data=data, headers={
            "Content-Type": "application/x-www-form-urlencoded", "X-Requested-With": "XMLHttpRequest", "User-Agent": UA})
        resp = op.open(req, timeout=20)
        body = decode_body(resp.read(), resp.headers.get("Content-Encoding", ""))
        r = describe("login", resp.status, body); r["extra"] = body[:200]
        results["login"] = r
    except Exception as e:
        results["login"] = {"status": f"ERR {type(e).__name__}: {e}", "len": 0, "anubis": False, "wall_premium": False, "initCDN": False, "head": ""}
    try:
        resp = op.open(MIRROR + PROBE_PATH, timeout=20)
        body = decode_body(resp.read(), resp.headers.get("Content-Encoding", ""))
        results["card"] = describe("card", resp.status, body)
    except Exception as e:
        results["card"] = {"status": f"ERR {type(e).__name__}: {e}", "len": 0, "anubis": False, "wall_premium": False, "initCDN": False, "head": ""}
    try:
        params = f"id={MOVIE_ID}&translator_id={TID}&favs=0&is_camrip=0&is_ads=0&is_director=0&action=get_movie"
        req = urllib.request.Request(MIRROR + f"/ajax/get_cdn_series/?t={int(time.time()*1000)}", data=params.encode(), headers={
            "Content-Type": "application/x-www-form-urlencoded; charset=UTF-8",
            "X-Requested-With": "XMLHttpRequest", "Origin": MIRROR, "User-Agent": UA})
        resp = op.open(req, timeout=25)
        body = decode_body(resp.read(), resp.headers.get("Content-Encoding", ""))
        r = describe("ajax", resp.status, body); r["extra"] = body[:300]
        results["ajax"] = r
    except Exception as e:
        results["ajax"] = {"status": f"ERR {type(e).__name__}: {e}", "len": 0, "anubis": False, "wall_premium": False, "initCDN": False, "head": ""}
    report("python/urllib (OpenSSL)", ["home", "anubis_solve", "home2", "login", "card", "ajax"], results)
    return results

# ---------- Вариант 2/3: tls-client (uTLS-подмена отпечатка Chrome) ----------
def run_tlsclient(profile):
    try:
        s = tls_client.Session(client_identifier=profile, random_tls_extension_order=True)
    except Exception:
        s = tls_client.Session(client_identifier=profile)
    s.headers.update({"User-Agent": UA})
    results = {}
    def do(name, fn):
        try:
            r = fn()
            body = r.text or ""
            info = describe(name, r.status_code, body)
            if name in ("login", "ajax"): info["extra"] = body[:300]
            results[name] = info
        except Exception as e:
            results[name] = {"status": f"ERR {type(e).__name__}: {e}", "len": 0, "anubis": False, "wall_premium": False, "initCDN": False, "head": ""}
    do("home", lambda: s.get(MIRROR + "/", timeout=20))
    home_html = None
    try: home_html = s.get(MIRROR + "/", timeout=20).text
    except Exception: pass
    if home_html and "anubis_challenge" in home_html:
        url = solve_anubis(home_html, MIRROR)
        try:
            r2 = s.get(url, timeout=20)
            results["anubis_solve"] = {"status": r2.status_code, "len": len(r2.text or ""), "anubis": "anubis_challenge" in (r2.text or ""), "wall_premium": False, "initCDN": False, "head": (r2.text or "")[:80]}
            r3 = s.get(MIRROR + "/", timeout=20)
            results["home2"] = describe("home2", r3.status_code, r3.text or "")
        except Exception as e:
            results["anubis_solve"] = {"status": f"ERR {type(e).__name__}: {e}", "len": 0, "anubis": False, "wall_premium": False, "initCDN": False, "head": ""}
    do("login", lambda: s.post(MIRROR + "/ajax/login/", timeout=20,
        data={"login_name": LOGIN, "login_password": PASSWORD, "login_not_save": ""},
        headers={"Content-Type": "application/x-www-form-urlencoded", "X-Requested-With": "XMLHttpRequest"}))
    do("card", lambda: s.get(MIRROR + PROBE_PATH, timeout=20))
    params = {"id": str(MOVIE_ID), "translator_id": str(TID), "favs": "0", "is_camrip": "0", "is_ads": "0", "is_director": "0", "action": "get_movie"}
    do("ajax", lambda: s.post(MIRROR + f"/ajax/get_cdn_series/?t={int(time.time()*1000)}", timeout=25, data=params,
        headers={"Content-Type": "application/x-www-form-urlencoded; charset=UTF-8", "X-Requested-With": "XMLHttpRequest", "Origin": MIRROR}))
    report(f"tls-client {profile} (uTLS)", ["home", "anubis_solve", "home2", "login", "card", "ajax"], results)
    return results

if __name__ == "__main__":
    all_results = {}
    all_results["python"] = run_python()
    for prof in ("chrome_124", "chrome_120"):
        try:
            all_results[prof] = run_tlsclient(prof)
        except Exception as e:
            print(f"{prof}: не поддерживается — {e}")
    out = os.path.join(HERE, f"probe_results_{time.strftime('%Y%m%d_%H%M%S')}.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(all_results, f, ensure_ascii=False, indent=1)
    print("\nJSON:", out)
