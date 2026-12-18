FROM maven:3.9.12-eclipse-temurin-17 AS build
WORKDIR /build
COPY document-service/pom.xml ./pom.xml
COPY document-service/src ./src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:17-jre-noble
RUN apt-get update && apt-get install -y --no-install-recommends libreoffice-writer fonts-noto-cjk fonts-liberation fontconfig \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --create-home --uid 10001 paperly
WORKDIR /app
COPY --from=build /build/target/document-service-0.1.0-exec.jar /app/app.jar
COPY word模版.docx /app/word模版.docx
COPY examples /app/examples
RUN mkdir /app/output && chown paperly:paperly /app/output
USER paperly
ENV PAPERLY_SOFFICE=soffice
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
CMD ["--request=/app/examples/report.json", "--template=/app/word模版.docx", "--output=/app/output"]
