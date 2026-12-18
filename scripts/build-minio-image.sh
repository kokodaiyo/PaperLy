#!/usr/bin/env bash
set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"
for executable in docker curl python3; do
  if ! command -v "$executable" >/dev/null 2>&1; then echo "缺少 $executable，请先安装后再构建 MinIO。" >&2; exit 1; fi
done
MINIO_RELEASE=RELEASE.2025-04-22T22-12-26Z
MINIO_IMAGE="${PAPERLY_MINIO_IMAGE:-paperly/minio:$MINIO_RELEASE}"
MINIO_ARCH="${PAPERLY_MINIO_ARCH:-$(docker version --format '{{.Server.Arch}}')}"
case "$MINIO_ARCH" in
  arm64|aarch64) MINIO_ARCH=arm64 ;;
  amd64|x86_64) MINIO_ARCH=amd64 ;;
  *) echo "不支持的镜像架构：$MINIO_ARCH（支持 arm64、amd64）" >&2; exit 1 ;;
esac
MINIO_CACHE="$PROJECT_ROOT/.work/minio-dist"
MINIO_CONTEXT="$MINIO_CACHE/linux-$MINIO_ARCH"
mkdir -p "$MINIO_CONTEXT"
fetch() {
  curl --fail --location --silent --show-error --retry 2 --connect-timeout 10 --max-time 1800 \
    -H "Accept: ${3:-application/octet-stream}" "$1" -o "$2.part"
  mv "$2.part" "$2"
}
# GitHub's release asset API avoids unavailable Docker registries and stalled github.com download pages.
if [[ ! -f "$MINIO_CACHE/release.json" ]]; then
  fetch "https://api.github.com/repos/minio/minio/releases/tags/$MINIO_RELEASE" "$MINIO_CACHE/release.json" application/vnd.github+json
fi
MINIO_CHECKSUM_URL="$(python3 - "$MINIO_CACHE/release.json" "$MINIO_RELEASE" "$MINIO_ARCH" <<'PY'
import json,sys
release=json.load(open(sys.argv[1])); name='minio.linux-'+sys.argv[3]+'.'+sys.argv[2]+'.sha256sum'
print(next(a['url'] for a in release['assets'] if a['name']==name)+'?download=1')
PY
)"
if [[ ! -f "$MINIO_CONTEXT/minio.sha256sum" ]]; then fetch "$MINIO_CHECKSUM_URL" "$MINIO_CONTEXT/minio.sha256sum"; fi
if [[ ! -f "$MINIO_CONTEXT/minio" ]]; then
  # The official APK contains the same static executable, compressed to about one third of its size.
  MINIO_PACKAGE_URL="$(python3 - "$MINIO_CACHE/release.json" "$MINIO_ARCH" <<'PY_PACKAGE'
import json,sys
arch={'arm64':'aarch64','amd64':'x86_64'}[sys.argv[2]]
assets=json.load(open(sys.argv[1]))['assets']
print(next(a['url'] for a in assets if a['name'].startswith('minio_') and a['name'].endswith('_'+arch+'.apk'))+'?download=1')
PY_PACKAGE
)"
  MINIO_PACKAGE_HASH_URL="$(python3 - "$MINIO_CACHE/release.json" "$MINIO_ARCH" <<'PY_PACKAGE_HASH'
import json,sys
arch={'arm64':'aarch64','amd64':'x86_64'}[sys.argv[2]]
assets=json.load(open(sys.argv[1]))['assets']
print(next(a['url'] for a in assets if a['name'].startswith('minio_') and a['name'].endswith('_'+arch+'.apk.sha256sum'))+'?download=1')
PY_PACKAGE_HASH
)"
  fetch "$MINIO_PACKAGE_HASH_URL" "$MINIO_CONTEXT/package.sha256sum"
  fetch "$MINIO_PACKAGE_URL" "$MINIO_CONTEXT/package.apk"
  python3 - "$MINIO_CONTEXT" <<'PY_EXTRACT'
import hashlib,pathlib,shutil,sys,tarfile
root=pathlib.Path(sys.argv[1]); expected=root.joinpath('package.sha256sum').read_text().split()[0]
md=hashlib.sha256()
with root.joinpath('package.apk').open('rb') as f:
    for block in iter(lambda:f.read(1024*1024),b''):md.update(block)
assert md.hexdigest()==expected, 'Official package checksum mismatch'
with tarfile.open(root/'package.apk','r:gz',ignore_zeros=True) as archive:
    files=[m for m in archive.getmembers() if m.isfile() and m.name in ('usr/local/bin/minio','usr/bin/minio')]
    assert len(files)==1, 'Package must contain one MinIO executable'
    with archive.extractfile(files[0]) as src,root.joinpath('minio').open('wb') as dst:shutil.copyfileobj(src,dst)
PY_EXTRACT
fi
MINIO_HASH="$(python3 - "$MINIO_CONTEXT" <<'PY'
import hashlib,pathlib,re,sys
root=pathlib.Path(sys.argv[1]); expected=root.joinpath('minio.sha256sum').read_text().split()[0]
assert re.fullmatch('[0-9a-f]{64}',expected), 'Invalid official checksum file'
md=hashlib.sha256()
with root.joinpath('minio').open('rb') as stream:
    for block in iter(lambda:stream.read(1024*1024),b''):md.update(block)
actual=md.hexdigest()
assert actual==expected, 'MinIO checksum mismatch: remove the cached binary and download again'
print(actual)
PY
)"
if [[ ! -f "$MINIO_CACHE/LICENSE" ]]; then
  fetch "https://api.github.com/repos/minio/minio/contents/LICENSE?ref=$MINIO_RELEASE" "$MINIO_CACHE/license-response.json" application/vnd.github+json
  python3 - "$MINIO_CACHE" <<'PY'
import base64,json,pathlib,sys
root=pathlib.Path(sys.argv[1]); data=json.loads(root.joinpath('license-response.json').read_text())
root.joinpath('LICENSE').write_bytes(base64.b64decode(data['content']))
PY
fi
cp "$MINIO_CACHE/LICENSE" "$MINIO_CONTEXT/LICENSE"
cp deploy/minio/Dockerfile "$MINIO_CONTEXT/Dockerfile"
cat > "$MINIO_CONTEXT/.dockerignore" <<'DOCKERIGNORE'
*
!Dockerfile
!minio
!LICENSE
DOCKERIGNORE
printf '构建 %s（linux/%s，SHA-256 已验证）\n' "$MINIO_IMAGE" "$MINIO_ARCH"
docker build --pull=false --platform "linux/$MINIO_ARCH" \
  --build-arg "MINIO_RELEASE=$MINIO_RELEASE" --build-arg "MINIO_SHA256=$MINIO_HASH" \
  -t "$MINIO_IMAGE" "$MINIO_CONTEXT"
docker run --rm --pull=never --platform "linux/$MINIO_ARCH" "$MINIO_IMAGE" --version
printf '镜像已就绪：%s\n' "$MINIO_IMAGE"
