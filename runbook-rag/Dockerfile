FROM eclipse-temurin:21-jdk AS build
WORKDIR /build
COPY src/ src/
RUN javac -encoding UTF-8 -d out src/*.java

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/out out/
COPY examples/ examples/
COPY index.html .
RUN mkdir data && chown 10001:10001 data
USER 10001:10001
ENV BIND=0.0.0.0
EXPOSE 8787
ENTRYPOINT ["java","-cp","out","Main"]
