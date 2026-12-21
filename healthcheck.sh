#!/usr/bin/env bash
# Health check de las fuentes — verifica que los endpoints clave respondan.
# Exit 0 = todo ok; exit 1 = alguna fuente falla (imprime resumen).
set -uo pipefail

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

# NovelCool (API POST mínima)
NC=$(curl -s --max-time 20 -A "$UA" -X POST "https://api.novelcool.com/elite/hot/" \
  -H "Content-Type: application/json" -d '{"appId":202,"secret":"","lang":"es"}' -w '\n%{http_code}')
[[ "${NC##*$'\n'}" == "200" ]] || FAILURES+=("NovelCool API: HTTP ${NC##*$'\n'}")

# Webtoons (ranking ES)
check "Webtoons"          "https://www.webtoons.com/es/ranking/trending" 200 'webtoon_list'

# ---------- imágenes CDN (una portada real por fuente) ----------
# Cada CDN tiene su política de Referer: lectortmo lo PROHIBE, webtoons/manhwaweb lo EXIGEN.
img_check() { # name, list_url, referer(""=none), url_regex
  local name="$1" url="$2" ref="$3" rx="$4" img code
  img=$(curl -sL --max-time 20 -A "$UA" "$url" \
        | grep -oE "$rx" | sed -n '1p' | sed 's|\\/|/|g')
  [[ -n "$img" ]] || { FAILURES+=("$name: no se extrajo URL de imagen"); return; }
  if [[ -n "$ref" ]]; then
    code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" -e "$ref" "$img")
  else
    code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" "$img")
  fi
  [[ "$code" == "200" ]] || FAILURES+=("$name CDN: HTTP $code — $img")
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
RN_HEADERS=$(mktemp "${TMPDIR:-/tmp}/rn-headers.XXXXXX"); RN_STUB=$(curl -s -D "$RN_HEADERS" --max-time 20 -A "$UA" "https://rncalation.online/")
RN_CK=$(grep -i "set-cookie" "$RN_HEADERS" | grep -oE 'mv_ck=[^;]+' | sed -n '1p')
if [[ -z "$RN_CK" ]] || ! grep -q "mv-verifying" <<< "$RN_STUB"; then
  FAILURES+=("Rncalation gate: no llegó el stub mv_ck (¿gate desactivado o roto?)")
else
  RN_REAL=$(curl -s --max-time 20 -A "$UA" -H "Cookie: $RN_CK" "https://rncalation.online/")
  if grep -q "mv-verifying" <<< "$RN_REAL" || [[ ${#RN_REAL} -lt 10000 ]]; then
    FAILURES+=("Rncalation gate: retry con mv_ck no devolvió página real")
  fi
fi
rm -f "$RN_HEADERS"
img_check "Webtoons img"      "https://www.webtoons.com/es/ranking/trending" "https://www.webtoons.com/"  'https://webtoon-phinf\.pstatic\.net[^"]+'

# NovelCool: el listado es POST con credenciales de la app
NC_IMG=$(curl -s --max-time 20 -A "$UA" -X POST "https://api.novelcool.com/elite/hot/" \
  -H "Content-Type: application/json" \
  -d '{"appId":"202201290625004","secret":"c73a8590641781f203660afca1d37ada","lang":"es"}' \
  | grep -oE 'https:\\/\\/img\.novelcool\.com[^"]+' | sed -n '1p' | sed 's|\\/|/|g')
if [[ -z "$NC_IMG" ]]; then
  FAILURES+=("NovelCool img: no se extrajo URL")
else
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 15 -A "$UA" "$NC_IMG")
  [[ "$code" == "200" ]] || FAILURES+=("NovelCool CDN: HTTP $code — $NC_IMG")
fi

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
