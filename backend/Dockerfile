# Build stage: compile with the JDK, cache dependencies separately from
# source so a source-only change doesn't re-download the internet.
# Digest-pinned so a rebuild gets the same base; bump both by hand.
FROM eclipse-temurin:25-jdk@sha256:ce2ef9d2d67a68de5e196d4de9d743327c44a10b57fe02ec39f572c652cacfd3 AS build
WORKDIR /app

COPY --chmod=755 mvnw .
COPY .mvn .mvn
COPY pom.xml .
RUN ./mvnw -B dependency:go-offline

COPY src src
# The build context has no .git, so CI passes the commit in for /actuator/info.
# Declared after go-offline so a new commit doesn't redo the dependency layer.
ARG COMMIT=unknown
RUN ./mvnw -B -DskipTests -Dawb.commit="$COMMIT" package \
	&& cp target/*.jar app.jar \
	&& java -Djarmode=tools -jar app.jar extract --layers --destination extracted

# Runtime stage: JRE only, no build tooling or source in the final image.
FROM eclipse-temurin:25-jre@sha256:4ed132f6832e9804b123e89a849a7b4502756ae64a4ee08ebab939d9d5d0a9fa AS runtime
WORKDIR /app

RUN useradd --system --no-create-home awb
USER awb

# Least-changing layer first, so a code-only change only ships application/.
COPY --from=build /app/extracted/dependencies/ ./
COPY --from=build /app/extracted/snapshot-dependencies/ ./
COPY --from=build /app/extracted/application/ ./

EXPOSE 8080
# Prod unless told otherwise, so a deploy that forgets the profile fails on the
# missing prod settings instead of running dev values. Compose sets it back.
ENV SPRING_PROFILES_ACTIVE=prod
# The JVM caps heap at 25% of container memory by default, too low for a box that only runs this.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
