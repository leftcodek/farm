FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
RUN chmod +x gradlew && ./gradlew installDist --no-daemon

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/build/install/farm ./
# Render free tier gives 512 MB; keep the heap small so the container is not OOM-killed.
ENV JAVA_OPTS="-Xmx256m -XX:MaxMetaspaceSize=96m"
EXPOSE 8080
CMD ["./bin/farm"]
