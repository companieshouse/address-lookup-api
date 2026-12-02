FROM eclipse-temurin:25-jre

COPY iboss-root-ca-certificate.cer /usr/local/share/ca-certificates/iboss-root-ca.crt
RUN update-ca-certificates \
    && keytool -importcert -noprompt -trustcacerts \
        -alias companieshouse-iboss-root-ca \
        -file /usr/local/share/ca-certificates/iboss-root-ca.crt \
        -cacerts -storepass changeit

WORKDIR /app
COPY --chown=10001:10001 target/address-lookup-dashboard-*.jar app.jar
USER 10001:10001
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
