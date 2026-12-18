# Official MinIO release binary, verified by scripts/build-minio-image.sh before COPY.
# This digest is the Alpine 3.23.4 multi-platform manifest.
ARG BASE_IMAGE=alpine@sha256:5b10f432ef3da1b8d4c7eb6c487f2f5a8f096bc91145e68878dd4a5019afde11
FROM ${BASE_IMAGE}
ARG MINIO_RELEASE=RELEASE.2025-04-22T22-12-26Z
ARG MINIO_SHA256
LABEL org.opencontainers.image.title="PaperLy MinIO" \
      org.opencontainers.image.version="${MINIO_RELEASE}" \
      org.opencontainers.image.source="https://github.com/minio/minio" \
      org.opencontainers.image.licenses="AGPL-3.0-only" \
      cn.paperly.minio.binary-sha256="${MINIO_SHA256}"
COPY --chmod=0755 minio /usr/local/bin/minio
COPY LICENSE /usr/share/licenses/minio/LICENSE
RUN addgroup -S -g 10001 minio \
    && adduser -S -D -H -u 10001 -G minio minio \
    && mkdir /data && chown minio:minio /data
USER 10001:10001
ENV MINIO_UPDATE=off
EXPOSE 9000 9001
VOLUME ["/data"]
HEALTHCHECK --interval=5s --timeout=3s --retries=20 CMD wget -q -O /dev/null http://127.0.0.1:9000/minio/health/live || exit 1
ENTRYPOINT ["/usr/local/bin/minio"]
CMD ["server", "/data", "--console-address", ":9001"]
