#!/usr/bin/env bash
# Automated end-to-end regression test verifying .deb relocation + install/upgrade/remove
# into a fresh non-com.termux sandbox prefix (/data/user/0/com.aura.ai/files/usr) for gh + android-tools + ca-certificates + npm.
# Fails CI immediately on any permission/relocation/dpkg/ELF/symlink/maintainer-script error.
set -euo pipefail
umask 022

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
BRIDGE_DIR="$ROOT_DIR/agy_ide_bridge"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/aura_deb_regtest.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

echo "[regtest] 1. Building relocate-debs tool..."
BRIDGE_BIN="$WORK/agy_ide_bridge"
(cd "$BRIDGE_DIR" && go build -o "$BRIDGE_BIN" ./cmd/relocate-debs)

if ! command -v dpkg >/dev/null 2>&1 || ! command -v dpkg-deb >/dev/null 2>&1; then
    echo "[regtest] dpkg / dpkg-deb unavailable; running Go debrelocate & dsh suites directly..."
    (cd "$BRIDGE_DIR" && go test -count=1 ./pkg/debrelocate ./pkg/dsh)
    echo "[regtest] OK (Go unit suites passed)"
    exit 0
fi

SH_BIN="$(command -v sh)"
SANDBOX="$WORK/rootfs"
VIRTUAL_PREFIX="/data/user/0/com.aura.ai/files/usr"
VIRTUAL_FILES="/data/user/0/com.aura.ai/files"
VIRTUAL_HOME="$VIRTUAL_FILES/home"
PREFIX="$SANDBOX$VIRTUAL_PREFIX"
FILES_ROOT="$SANDBOX$VIRTUAL_FILES"
HOME_DIR="$SANDBOX$VIRTUAL_HOME"
ADMINDIR="$PREFIX/var/lib/dpkg"

mkdir -p "$PREFIX/bin" "$PREFIX/lib" "$PREFIX/etc/apt/trusted.gpg.d" "$PREFIX/share/termux-keyring" \
         "$PREFIX/var/cache/apt/archives" "$PREFIX/var/lib/dpkg/info" "$PREFIX/var/lib/dpkg/updates" \
         "$PREFIX/var/lib/dpkg/alternatives" "$PREFIX/tmp" "$HOME_DIR"
: > "$ADMINDIR/status"
: > "$ADMINDIR/available"

# Provide /bin/sh inside prefix and a real dpkg.distrib wrapper pointing --root at SANDBOX
cat > "$PREFIX/bin/sh" <<EOF
#!$SH_BIN
exec $SH_BIN "\$@"
EOF
chmod 0755 "$PREFIX/bin/sh"

cp "$BRIDGE_BIN" "$PREFIX/bin/agy_ide_bridge"
chmod 0755 "$PREFIX/bin/agy_ide_bridge"

HOST_ARCH="$(dpkg --print-architecture)"
REAL_DPKG="$(command -v dpkg.distrib || command -v dpkg)"
cat > "$PREFIX/bin/dpkg.distrib" <<EOF
#!$SH_BIN
PATH="\$PATH:/usr/sbin:/sbin" "$REAL_DPKG" --root="$SANDBOX" --admindir="$ADMINDIR" --force-architecture --force-depends --force-not-root --force-script-chrootless "\$@"
EOF
chmod 0755 "$PREFIX/bin/dpkg.distrib"

# Managed Aura dpkg wrapper (matches LocalEnvironmentManager.buildDpkgWrapperScriptText)
cat > "$PREFIX/bin/dpkg" <<EOF
#!$SH_BIN
set -e
TARGET_PREFIX="${VIRTUAL_PREFIX}"
TARGET_HOME="${VIRTUAL_HOME}"
TARGET_FILES="${VIRTUAL_FILES}"
REAL="$PREFIX/bin/dpkg.distrib"
BRIDGE="$PREFIX/bin/agy_ide_bridge"

install=0
for a in "\$@"; do
    case "\$a" in
        --install|--unpack|--record-avail|-i|-A) install=1 ;;
    esac
done
[ "\$install" = 1 ] || exec "\$REAL" "\$@"

TMP="\${TMPDIR:-$PREFIX/tmp}"
work="\$(mktemp -d "\$TMP/aura-dpkg-test.XXXXXX")"
trap 'rm -rf "\$work"' EXIT
_tab="\$(printf '\t')"
map_file="\$work/map.tsv"
pidx=0
for a in "\$@"; do
    case "\$a" in
        *.deb)
            [ -f "\$a" ] || continue
            pidx=\$((pidx + 1))
            mkdir -p "\$work/p\$pidx"
            "\$BRIDGE" relocate-debs --prefix "\$TARGET_PREFIX" --home "\$TARGET_HOME" --files-root "\$TARGET_FILES" --out-dir "\$work/p\$pidx" "\$a" >> "\$map_file"
            ;;
    esac
done

count=\$#
i=0
while [ "\$i" -lt "\$count" ]; do
    a="\$1"
    shift
    i=\$((i + 1))
    mapped=""
    if [ -s "\$map_file" ]; then
        while IFS="\$_tab" read -r k v; do
            if [ "\$k" = "\$a" ] && [ -n "\$v" ]; then mapped="\$v"; break; fi
        done < "\$map_file"
    fi
    [ -n "\$mapped" ] && a="\$mapped"
    set -- "\$@" "\$a"
done
"\$REAL" "\$@"
EOF
chmod 0755 "$PREFIX/bin/dpkg"

# Helper to build realistic Termux-layout .deb built for /data/data/com.termux/files/usr
make_termux_deb() {
    local name="$1" version="$2" out_deb="$3" staging="$4"
    mkdir -p "$staging/DEBIAN"
    chmod 0755 "$staging/DEBIAN"
    cat > "$staging/DEBIAN/control" <<EOF
Package: $name
Version: $version
Architecture: $HOST_ARCH
Maintainer: Termux Regtest <test@termux.dev>
Description: Regression test package for $name
EOF
    chmod 0644 "$staging/DEBIAN/control"
    dpkg-deb --root-owner-group -Zxz -b "$staging" "$out_deb" >/dev/null
}

echo "[regtest] 2. Creating mock Termux .deb archives (ca-certificates, gh, android-tools, npm)..."
DEB_CACHE="$PREFIX/var/cache/apt/archives"

# ca-certificates 1:2026.12.03
S1="$WORK/s_ca1"
mkdir -p "$S1/data/data/com.termux/files/usr/etc/tls" "$S1/DEBIAN"
printf 'CERT_BUNDLE_V1\n' > "$S1/data/data/com.termux/files/usr/etc/tls/cert.pem"
printf '/data/data/com.termux/files/usr/etc/tls/cert.pem\n' > "$S1/DEBIAN/conffiles"
cat > "$S1/DEBIAN/postinst" <<'EOF'
#!/data/data/com.termux/files/usr/bin/sh
set -e
test -f "${DPKG_ROOT:-}/data/data/com.termux/files/usr/etc/tls/cert.pem"
EOF
chmod 0755 "$S1/DEBIAN/postinst"
make_termux_deb "ca-certificates" "1:2026.12.03" "$DEB_CACHE/ca-certificates_1%3a2026.12.03_all.deb" "$S1"

# ca-certificates upgrade 1:2026.12.04
S1B="$WORK/s_ca2"
mkdir -p "$S1B/data/data/com.termux/files/usr/etc/tls" "$S1B/DEBIAN"
printf 'CERT_BUNDLE_V2\n' > "$S1B/data/data/com.termux/files/usr/etc/tls/cert.pem"
printf '/data/data/com.termux/files/usr/etc/tls/cert.pem\n' > "$S1B/DEBIAN/conffiles"
cat > "$S1B/DEBIAN/postinst" <<'EOF'
#!/data/data/com.termux/files/usr/bin/sh
set -e
grep -q CERT_BUNDLE_V2 "${DPKG_ROOT:-}/data/data/com.termux/files/usr/etc/tls/cert.pem"
EOF
chmod 0755 "$S1B/DEBIAN/postinst"
make_termux_deb "ca-certificates" "1:2026.12.04" "$DEB_CACHE/ca-certificates_1%3a2026.12.04_all.deb" "$S1B"

# gh with ELF-magic binary + .pc + abs/rel symlinks
S2="$WORK/s_gh"
mkdir -p "$S2/data/data/com.termux/files/usr/bin" "$S2/data/data/com.termux/files/usr/lib/pkgconfig" "$S2/DEBIAN"
printf '\177ELF\002\001\001/data/data/com.termux/files/usr/lib\0GH_ELF_OK' > "$S2/data/data/com.termux/files/usr/bin/gh"
chmod 0755 "$S2/data/data/com.termux/files/usr/bin/gh"
EXPECTED_GH_SHA="$(sha256sum "$S2/data/data/com.termux/files/usr/bin/gh" | awk '{print $1}')"
printf 'prefix=/data/data/com.termux/files/usr\n' > "$S2/data/data/com.termux/files/usr/lib/pkgconfig/gh.pc"
ln -s /data/data/com.termux/files/usr/bin/gh "$S2/data/data/com.termux/files/usr/bin/gh-abs"
ln -s gh "$S2/data/data/com.termux/files/usr/bin/gh-rel"
cat > "$S2/DEBIAN/postinst" <<'EOF'
#!/data/data/com.termux/files/usr/bin/sh
set -e
test -x "${DPKG_ROOT:-}/data/data/com.termux/files/usr/bin/gh"
EOF
chmod 0755 "$S2/DEBIAN/postinst"
make_termux_deb "gh" "2.108.0" "$DEB_CACHE/gh_2.108.0_${HOST_ARCH}.deb" "$S2"

# android-tools with ELF-magic adb
S3="$WORK/s_adb"
mkdir -p "$S3/data/data/com.termux/files/usr/bin" "$S3/DEBIAN"
printf '\177ELF\002\001\001/data/data/com.termux/files/usr/lib\0ADB_ELF_OK' > "$S3/data/data/com.termux/files/usr/bin/adb"
chmod 0755 "$S3/data/data/com.termux/files/usr/bin/adb"
EXPECTED_ADB_SHA="$(sha256sum "$S3/data/data/com.termux/files/usr/bin/adb" | awk '{print $1}')"
make_termux_deb "android-tools" "37.0.1" "$DEB_CACHE/android-tools_37.0.1_${HOST_ARCH}.deb" "$S3"

# npm with lib/cache & undici/lib/web/cache files
S4="$WORK/s_npm"
mkdir -p "$S4/data/data/com.termux/files/usr/lib/node_modules/npm/node_modules/make-fetch-happen/lib/cache" \
         "$S4/data/data/com.termux/files/usr/lib/node_modules/npm/node_modules/undici/lib/web/cache" \
         "$S4/DEBIAN"
printf 'module.exports = {};\n' > "$S4/data/data/com.termux/files/usr/lib/node_modules/npm/node_modules/make-fetch-happen/lib/cache/policy.js"
printf 'module.exports = {};\n' > "$S4/data/data/com.termux/files/usr/lib/node_modules/npm/node_modules/undici/lib/web/cache/cache.js"
make_termux_deb "npm" "12.2.3" "$DEB_CACHE/npm_12.2.3_all.deb" "$S4"

echo "[regtest] 3. Installing packages through bin/dpkg wrapper (DPKG_FRONTEND_LOCKED=1)..."
export DPKG_FRONTEND_LOCKED=1
"$PREFIX/bin/dpkg" -i \
    "$DEB_CACHE/ca-certificates_1%3a2026.12.03_all.deb" \
    "$DEB_CACHE/gh_2.108.0_${HOST_ARCH}.deb" \
    "$DEB_CACHE/android-tools_37.0.1_${HOST_ARCH}.deb" \
    "$DEB_CACHE/npm_12.2.3_all.deb"

echo "[regtest] 4. Verifying installation layout, ELF preservation, symlinks, maintainer scripts, and dpkg --audit..."
[ ! -e "$SANDBOX/data/data/com.termux" ] || { echo "FAIL: com.termux created in sandbox"; exit 1; }
[ -f "$PREFIX/etc/tls/cert.pem" ]
[ -x "$PREFIX/bin/gh" ]
[ -x "$PREFIX/bin/adb" ]
[ -f "$PREFIX/lib/node_modules/npm/node_modules/make-fetch-happen/lib/cache/policy.js" ]
[ -f "$PREFIX/lib/node_modules/npm/node_modules/undici/lib/web/cache/cache.js" ]

GOT_GH_SHA="$(sha256sum "$PREFIX/bin/gh" | awk '{print $1}')"
GOT_ADB_SHA="$(sha256sum "$PREFIX/bin/adb" | awk '{print $1}')"
[ "$GOT_GH_SHA" = "$EXPECTED_GH_SHA" ] || { echo "FAIL: gh ELF binary modified!"; exit 1; }
[ "$GOT_ADB_SHA" = "$EXPECTED_ADB_SHA" ] || { echo "FAIL: adb ELF binary modified!"; exit 1; }

grep -q "prefix=/data/user/0/com.aura.ai/files/usr" "$PREFIX/lib/pkgconfig/gh.pc"
[ "$(readlink "$PREFIX/bin/gh-abs")" = "/data/user/0/com.aura.ai/files/usr/bin/gh" ]
[ "$(readlink "$PREFIX/bin/gh-rel")" = "gh" ]

DANGLING_CNT="$(find "$PREFIX" -type l -lname '*com.termux*' | wc -l)"
[ "$DANGLING_CNT" -eq 0 ] || { echo "FAIL: found $DANGLING_CNT com.termux symlinks"; exit 1; }
MAINT_CNT="$(grep -rl 'com\.termux' "$ADMINDIR/info"/*.postinst "$ADMINDIR/info"/*.preinst "$ADMINDIR/info"/*.prerm "$ADMINDIR/info"/*.postrm 2>/dev/null | wc -l || true)"
[ "$MAINT_CNT" -eq 0 ] || { echo "FAIL: found com.termux in maintainer scripts"; exit 1; }
AUDIT_OUT="$("$PREFIX/bin/dpkg" --audit)"
[ -z "$AUDIT_OUT" ] || { echo "FAIL: dpkg --audit not clean: $AUDIT_OUT"; exit 1; }

echo "[regtest] 5. Verifying upgrade (ca-certificates), remove (gh), and reinstall (gh)..."
"$PREFIX/bin/dpkg" -i "$DEB_CACHE/ca-certificates_1%3a2026.12.04_all.deb"
grep -q "CERT_BUNDLE_V2" "$PREFIX/etc/tls/cert.pem"
"$PREFIX/bin/dpkg" -r gh
[ ! -e "$PREFIX/bin/gh" ] || { echo "FAIL: gh still exists after remove"; exit 1; }
"$PREFIX/bin/dpkg" -i "$DEB_CACHE/gh_2.108.0_${HOST_ARCH}.deb"
[ -x "$PREFIX/bin/gh" ]
AUDIT_AFTER="$("$PREFIX/bin/dpkg" --audit)"
[ -z "$AUDIT_AFTER" ] || { echo "FAIL: dpkg --audit not clean after remove/reinstall: $AUDIT_AFTER"; exit 1; }

echo "[regtest] PASS: all install, upgrade, remove, reinstall, ELF, symlink, cache, and maintainer checks passed!"
