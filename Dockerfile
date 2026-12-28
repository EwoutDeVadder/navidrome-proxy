FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
ADD https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-core/2.17.2/jackson-core-2.17.2.jar lib/
ADD https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-databind/2.17.2/jackson-databind-2.17.2.jar lib/
ADD https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar lib/
COPY src/ src/
# Compiles Main and the classes it uses
RUN javac -cp "lib/*" -sourcepath src -d out src/Main.java

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg espeak-ng && rm -rf /var/lib/apt/lists/*
WORKDIR /app
# Holds the list of temporary songs
RUN mkdir -p /data && chown 1000:1000 /data
COPY --from=build --chmod=755 /app/lib/ lib/
COPY --from=build /app/out/ out/
USER 1000:1000
EXPOSE 9985
CMD ["java", "-cp", "out:lib/*", "Main"]