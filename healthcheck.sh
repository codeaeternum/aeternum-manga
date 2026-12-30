#!/usr/bin/env bash
# Health check de las fuentes — verifica que los endpoints clave respondan.
# Exit 0 = todo ok; exit 1 = alguna fuente falla (imprime resumen).
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
UA="Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
FAILURES=()
WARNINGS=()

check() { # name, url, expected_code, [grep-pattern]
  local name="$1" url="$2" want="$3" pat="${4:-}"
  local code body try
  # Ráfagas de Cloudflare/rate-limit devuelven 403 intermitentes — un
  # reintento corto evita falsos positivos antes de escalar a issue.
  for try in 1 2; do
    body=$(curl -sL --max-time 20 -A "$UA" -w '\n%{http_code}' "$url") || body=$'\n000'
    code="${body##*$'\n'}"
    [[ "$code" == "$want" || "$code" != "403" && "$code" != "000" && "$code" != "429" && "$code" != "503" ]] && break
    sleep 4
  done
  if [[ "$code" != "$want" ]]; then
    FAILURES+=("$name: HTTP $code (esperado $want) — $url")
    return
  fi
  if [[ -n "$pat" ]] && ! grep -q "$pat" <<< "$body"; then
    FAILURES+=("$name: respuesta sin patrón esperado ($pat) — $url")
  fi
}

# LectorTMOo + TuMangaHentai: una sola request prueba API + extracción de cover.
# Cloudflare desafía con 403 a IPs sin cf_clearance (especialmente runners de CI);
# 403 se registra como WARN, pero cualquier otro error (000/5xx/404/JSON roto/CDN != 200) es FAILURE.
tmo_check() { # name, url, img_regex
  local name="$1" url="$2" rx="$3"
  local code body try img cdn_code
  for try in 1 2; do
    body=$(curl -sL --max-time 20 -A "$UA" -w '\n%{http_code}' "$url") || body=$'\n000'
    code="${body##*$'\n'}"
    [[ "$code" == "200" || "$code" != "403" && "$code" != "000" && "$code" != "429" && "$code" != "503" ]] && break
    sleep 4
  done
  if [[ "$code" == "403" ]]; then
    WARNINGS+=("$name: HTTP 403 Cloudflare (ambiental sin cf_clearance) — $url")
    return
  fi
  if [[ "$code" != "200" ]]; then
    FAILURES+=("$name API: HTTP $code (esperado 200) — $url")
    return
  fi
  if ! grep -q '"data"' <<< "$body"; then
    FAILURES+=("$name API: respuesta sin patrón esperado (\"data\") — $url")
    return
  fi
  img=$(grep -oE "$rx" <<< "$body" | sed -n '1p' | sed 's|\\/|/|g')
  if [[ -z "$img" ]]; then
    FAILURES+=("$name img: no se extrajo URL de imagen")
    return
  fi
  cdn_code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" "$img")
  [[ "$cdn_code" == "200" ]] || FAILURES+=("$name CDN: HTTP $cdn_code — $img")
}

tmo_check "LectorTMOo"    "https://lectortmo.online/api/mangas?page=1"   'https:\\/\\/cdn\.lectortmoo\.com[^"]+'
tmo_check "TuMangaHentai" "https://tumangahentai.com/api/mangas?page=1"  'https:\\/\\/cdn\.tmohentaii\.com[^"]+'

# ManhwaWeb (backend Railway)
check "ManhwaWeb API"     "https://api.manhwaweb.com/manhwa/nuevos" 200

# Ikigai: landing + dominio activo dinámico
IKIGAI_LANDING=$(curl -sL --max-time 20 -A "$UA" "https://ikigaimangas.com")
if ! grep -q "Ir al sitio" <<< "$IKIGAI_LANDING"; then
  FAILURES+=("Ikigai: landing sin botón 'Ir al sitio'")
else
  CHUNK=$(grep -oE 'on:click="[^"]+\.js#[^"]+"' <<< "$IKIGAI_LANDING" | sed -n '1p' | grep -oE '[^"]+\.js')
  if [[ -n "$CHUNK" ]]; then
    ACTIVE=$(curl -sL --max-time 20 -A "$UA" "https://ikigaimangas.com/build/$CHUNK" | grep -oE 'i\("https://[^"]+"' | sed -n '1p' | grep -oE 'https://[^"]+')
    if [[ -z "$ACTIVE" ]]; then
      FAILURES+=("Ikigai: no se extrajo dominio activo del chunk $CHUNK")
    else
      check "Ikigai dominio activo ($ACTIVE)" "${ACTIVE%/}/series/" 200
    fi
  else
    FAILURES+=("Ikigai: landing sin chunk JS reconocible (cambió el markup)")
  fi
fi

# LeerCapitulo
check "LeerCapitulo"      "https://www.leercapitulo.co/"                 200 'lc-'

# Rncalation: las páginas devuelven el gate mv_ck/CF a curl; /sitemap.xml y
# /api/* no están gated — sitemap prueba dominio+origen, el API la data real.
check "Rncalation"        "https://rncalation.online/sitemap.xml"              200 'rncalation.online/comics/'
check "Rncalation API"    "https://rncalation.online/api/chapters/recent?offset=0&limit=10" 200 '/leer/'

# HentaiMode
check "HentaiMode"        "https://hentaimode.com/"                      200 'book-list'

# MangaPlus (API oficial — responde binario proto; 200 basta)
check "MangaPlus API"     "https://jumpg-webapi.tokyo-cdn.com/api/title_list/rankingV2?lang=esp&type=hottest&clang=esp" 200

# NovelCool: el check de API y el de portada van juntos más abajo, con el
# mismo payload que usa la extensión. Un HTTP 200 con error_code != success
# no cuenta como fuente viva.

# Webtoons (ranking ES)
check "Webtoons"          "https://www.webtoons.com/es/ranking/trending" 200 'webtoon_list'

# ---------- imágenes CDN (una portada real por fuente) ----------
# Cada CDN tiene su política de Referer: lectortmo lo PROHIBE, webtoons/manhwaweb lo EXIGEN.
img_check() { # name, list_url, referer(""=none), url_regex
  local name="$1" url="$2" ref="$3" rx="$4" img code try
  for try in 1 2; do
    img=$(curl -sL --max-time 20 -A "$UA" "$url" \
          | grep -oE "$rx" | sed -n '1p' | sed 's|\\/|/|g')
    if [[ -n "$img" ]]; then
      if [[ -n "$ref" ]]; then
        code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" -e "$ref" "$img")
      else
        code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" "$img")
      fi
      [[ "$code" == "200" ]] && return
    fi
    sleep 3
  done
  [[ -n "$img" ]] || { FAILURES+=("$name: no se extrajo URL de imagen"); return; }
  FAILURES+=("$name CDN: HTTP $code — $img")
}

img_check "ManhwaWeb img"     "https://api.manhwaweb.com/manhwa/nuevos"     "https://manhwaweb.com/"      'https://img[0-9]mw\.xyz[^"]+'
# LeerCapitulo: covers son rutas relativas /covers/... en el dominio principal
LC_IMG=$(curl -sL --max-time 20 -A "$UA" "https://www.leercapitulo.co/" \
  | grep -oE 'src="/covers/[^"]+\.(jpg|webp|png)[^"]*"' | sed -n '1p' | cut -d'"' -f2)
if [[ -z "$LC_IMG" ]]; then
  FAILURES+=("LeerCapitulo img: no se extrajo URL")
else
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" "https://www.leercapitulo.co$LC_IMG")
  [[ "$code" == "200" ]] || FAILURES+=("LeerCapitulo CDN: HTTP $code — $LC_IMG")
fi
img_check "HentaiMode img"    "https://hentaimode.com/"                     ""                            'https://[a-z0-9.-]*kmcdn\.top[^"]+'

# Rncalation: covers en el fragmento API — antes rutas relativas /uploads/covers/...,
# ahora absolutas en el subdominio CDN uploads.rncalation.online; aceptar ambas.
RN_IMG=$(curl -s --max-time 20 -A "$UA" "https://rncalation.online/api/chapters/recent?offset=0&limit=10" \
  | grep -oE 'src="(https://uploads\.rncalation\.online)?/uploads/covers/[^"]+\.(jpg|jpeg|png|webp)[^"]*"' | sed -n '1p' | cut -d'"' -f2)
if [[ -z "$RN_IMG" ]]; then
  FAILURES+=("Rncalation img: no se extrajo URL")
else
  [[ "$RN_IMG" != http* ]] && RN_IMG="https://rncalation.online$RN_IMG"
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" "$RN_IMG")
  [[ "$code" == "200" ]] || FAILURES+=("Rncalation CDN: HTTP $code — $RN_IMG")
fi

# Rncalation gate mv_ck: la extensión depende del flujo stub→cookie→retry.
# 1ª request espera el stub mv-verifying + Set-Cookie; la 2ª con la cookie
# debe devolver la página real — si el gate cambia, el interceptor se rompe.
# Un reintento corto evita falsos positivos por cortes de red intermitentes.
rn_gate_ok=0
for try in 1 2; do
  RN_HEADERS=$(mktemp "${TMPDIR:-/tmp}/rn-headers.XXXXXX")
  RN_STUB=$(curl -s -D "$RN_HEADERS" --max-time 20 -A "$UA" "https://rncalation.online/")
  RN_CK=$(grep -i "set-cookie" "$RN_HEADERS" | grep -oE 'mv_ck=[^;]+' | sed -n '1p')
  if [[ -n "$RN_CK" ]] && grep -q "mv-verifying" <<< "$RN_STUB"; then
    RN_REAL=$(curl -s --max-time 20 -A "$UA" -H "Cookie: $RN_CK" "https://rncalation.online/")
    if ! grep -q "mv-verifying" <<< "$RN_REAL" && [[ ${#RN_REAL} -ge 10000 ]]; then
      rn_gate_ok=1
    fi
  fi
  rm -f "$RN_HEADERS"
  [[ "$rn_gate_ok" == "1" ]] && break
  sleep 3
done
if [[ "$rn_gate_ok" != "1" ]]; then
  if [[ -z "${RN_CK:-}" ]] || ! grep -q "mv-verifying" <<< "${RN_STUB:-}"; then
    FAILURES+=("Rncalation gate: no llegó el stub mv_ck (¿gate desactivado o roto?)")
  else
    FAILURES+=("Rncalation gate: retry con mv_ck no devolvió página real")
  fi
fi
img_check "Webtoons img"      "https://www.webtoons.com/es/ranking/trending" "https://www.webtoons.com/"  'https://webtoon-phinf\.pstatic\.net[^"]+'

# NovelCool: POST con el payload real de la app (leído del módulo canónico).
# HTTP 200 no basta: el dummy viejo también devolvía 200 con "wrong app info".
novelcool_check() {
  local kt="$HERE/patches/modules/all/novelcool/src/eu/kanade/tachiyomi/extension/all/novelcool/NovelCool.kt"
  local payload body api_code cdn_code img try parsed
  payload=$(python3 - "$kt" <<'PY'
import json, re, sys
from pathlib import Path
text = Path(sys.argv[1]).read_text(encoding="utf-8")
app_id = re.search(r'APP_ID\s*=\s*"([^"]+)"', text)
secret = re.search(r'APP_SECRET\s*=\s*"([^"]+)"', text)
if not app_id or not secret:
    raise SystemExit("NovelCool.kt sin APP_ID/APP_SECRET")
print(json.dumps({
    "appId": app_id.group(1),
    "secret": secret.group(1),
    "lang": "es",
    "lc_type": "manga",
    "page": "1",
    "page_size": "20",
}))
PY
) || { FAILURES+=("NovelCool API: no se pudo leer el payload del módulo"); return; }

  for try in 1 2; do
    for api in "https://api.novelcool.com/elite/hot/" "http://api.novelcool.com/elite/hot/"; do
      body=$(curl -sS --max-time 15 \
        -A "$UA" -X POST "$api" \
        -H "Content-Type: application/json" -d "$payload" -w '\n%{http_code}') || body=$'\n000'
      api_code="${body##*$'\n'}"
      body="${body%$'\n'*}"
      parsed=$(python3 -c '
import json, sys
raw = sys.stdin.read()
try:
    data = json.loads(raw)
except json.JSONDecodeError:
    print("bad-json")
    raise SystemExit(0)
if data.get("error_code") != "success":
    print("api-error:" + str(data.get("error_code") or data.get("error_msg") or "unknown"))
    raise SystemExit(0)
items = data.get("list")
if not isinstance(items, list) or not items:
    print("empty-list")
    raise SystemExit(0)
cover = ""
for item in items:
    if isinstance(item, dict) and isinstance(item.get("cover"), str):
        cover = item["cover"].replace("\\/", "/")
        if "img.novelcool.com" in cover:
            break
print(cover or "no-img")
' <<< "$body")
      if [[ "$api_code" == "200" && "$parsed" == *img.novelcool.com* ]]; then
        img="$parsed"
        cdn_code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" "$img")
        if [[ "$cdn_code" != "200" && "$img" == https://img.novelcool.com* ]]; then
          img="${img/https:/http:}"
          cdn_code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" "$img")
        fi
        [[ "$cdn_code" == "200" ]] && return
      fi
    done
    sleep 3
  done
  if [[ "$api_code" != "200" ]]; then
    FAILURES+=("NovelCool API: HTTP $api_code (esperado 200)")
  elif [[ "$parsed" == bad-json ]]; then
    FAILURES+=("NovelCool API: respuesta no JSON")
  elif [[ "$parsed" == api-error:* ]]; then
    FAILURES+=("NovelCool API: ${parsed#api-error:}")
  elif [[ "$parsed" == empty-list ]]; then
    FAILURES+=("NovelCool API: listado vacío")
  elif [[ "$parsed" == no-img ]]; then
    FAILURES+=("NovelCool img: no se extrajo URL")
  else
    FAILURES+=("NovelCool CDN: HTTP ${cdn_code:-000} — $img")
  fi
}
novelcool_check

if [[ ${#WARNINGS[@]} -gt 0 ]]; then
  printf '%s\n' "AVISOS (${#WARNINGS[@]}):" "${WARNINGS[@]}"
fi

if [[ ${#FAILURES[@]} -eq 0 ]]; then
  if [[ ${#WARNINGS[@]} -gt 0 ]]; then
    echo "OK — fuentes operativas (${#WARNINGS[@]} aviso(s) Cloudflare)"
  else
    echo "OK — las 9 fuentes responden"
  fi
  exit 0
fi
printf '%s\n' "FALLOS (${#FAILURES[@]}):" "${FAILURES[@]}"
exit 1
