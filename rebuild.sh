#!/usr/bin/env bash
# Recompila todas las extensiones y regenera el repo (index.pb + index.min.json + APK/JAR).
# Sincroniza los módulos propios (patches/modules/) dentro del árbol fuente antes de compilar.
# Antes de nada corre ./healthcheck.sh como gate: si alguna fuente está caída
# imprime el resumen de fallos y aborta (saltar con --no-healthcheck).
# Uso: ./rebuild.sh [--no-healthcheck]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SRC_DIR="$HERE/../extensions-source"

if [[ "${1:-}" != "--no-healthcheck" ]]; then
  if ! "$HERE/healthcheck.sh"; then
    echo "rebuild abortado: healthcheck falló (--no-healthcheck para forzar)" >&2
    exit 1
  fi
fi

export JAVA_HOME=/opt/homebrew/opt/openjdk@17
export ANDROID_HOME="$HOME/Library/Android/sdk"

# La firma sale del entorno o de un archivo local fuera del repo.
# Nunca hardcodear KEY_STORE_PASSWORD / ALIAS / KEY_PASSWORD aquí.
SIGNING_ENV="${AETERNUM_SIGNING_ENV:-$HOME/.config/aeternum-manga/signing.env}"
if [[ -f "$SIGNING_ENV" ]]; then
  set -a
  # shellcheck disable=SC1090
  source "$SIGNING_ENV"
  set +a
fi
missing=()
for v in KEY_STORE_PASSWORD ALIAS KEY_PASSWORD; do
  [[ -n "${!v:-}" ]] || missing+=("$v")
done
if (( ${#missing[@]} )); then
  echo "rebuild abortado: faltan variables de firma: ${missing[*]}" >&2
  echo "Expórtalas o defínelas en \$HOME/.config/aeternum-manga/signing.env" >&2
  exit 1
fi
export KEY_STORE_PASSWORD ALIAS KEY_PASSWORD

# Auto-bump de versionCode en módulos cuyo código cambió
python3 "$HERE/version-bump.py"

# Módulos propios vendored -> sustituyen al módulo upstream del mismo nombre
for d in "$HERE"/patches/modules/*/*/; do
  rel="${d#"$HERE"/patches/modules/}"
  rm -rf "$SRC_DIR/src/$rel"
done
cp -R "$HERE"/patches/modules/* "$SRC_DIR/src/"

MODULES=(
  es:manhwaweb
  es:hentaimode
  es:ikigaimangas
  es:leercapitulo
  es:lectortmoo
  es:rncalation
  all:novelcool
  all:webtoons
  all:mangaplus
)

TASKS=()
for m in "${MODULES[@]}"; do
  TASKS+=(":src:$m:assembleRelease")
done

cd "$SRC_DIR"
./gradlew "${TASKS[@]}" --console=plain

cd "$HERE"
# Mismo gate que CI: firma + refs android vs stubs de Tachimanga.
python3 verify-jars.py
python3 build-repo.py
# Lo que Tachimanga descarga de verdad: jars referenciados por index.json.
python3 verify-jars.py --published
