FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY src src
COPY build.sh .
RUN sh build.sh
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/build/classes /app/classes
ENV PORT=8000 DATABASE_PATH=/data/tomato.journal
EXPOSE 8000
ENTRYPOINT ["java","-cp","/app/classes","tomato.Main"]
