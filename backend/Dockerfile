FROM maven:3.9.12-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml ./pom.xml
COPY document-service/pom.xml document-service/pom.xml
COPY backend/pom.xml backend/pom.xml
COPY document-service/src document-service/src
COPY backend/src backend/src
RUN mvn -B -pl backend -am -DskipTests package

FROM eclipse-temurin:17-jre-noble AS runtime-base
RUN useradd --create-home --uid 10001 paperly
WORKDIR /app
COPY word模版.docx /app/word模版.docx
RUN mkdir -p logs .work files && chown -R paperly:paperly logs .work files
USER paperly
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]

FROM runtime-base AS runtime
COPY --from=build /build/backend/target/paperly-backend-0.1.0.jar app.jar

FROM runtime-base AS worker-runtime
USER root
ARG PAPERLY_UBUNTU_APT_MIRROR
RUN if [ -n "$PAPERLY_UBUNTU_APT_MIRROR" ]; then \
      sed -i "s|^URIs: .*|URIs: $PAPERLY_UBUNTU_APT_MIRROR|" /etc/apt/sources.list.d/ubuntu.sources; \
    fi \
    && apt-get -o Acquire::Retries=3 update \
    && apt-get -o Acquire::Retries=3 install -y --no-install-recommends libreoffice-writer fonts-noto-cjk fonts-liberation fontconfig \
    && rm -rf /var/lib/apt/lists/*
USER paperly
ENV SPRING_MAIN_WEB_APPLICATION_TYPE=none PAPERLY_WORKER_ENABLED=true PAPERLY_SOFFICE=soffice

# Optional compose.packaged.yaml supplies the Maven output as a named build context.
FROM runtime-base AS runtime-packaged
COPY --from=packages /paperly-backend-0.1.0.jar app.jar

FROM worker-runtime AS worker-packaged
COPY --from=packages /paperly-backend-0.1.0.jar app.jar

FROM worker-runtime AS worker
COPY --from=build /build/backend/target/paperly-backend-0.1.0.jar app.jar
