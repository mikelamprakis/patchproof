# syntax=docker/dockerfile:1.7
# PatchProof in one image: the dashboard is built and bundled into the Spring Boot jar, so one port serves both.
# Used by deploy/compose.yaml; build by hand with: docker build -t patchproof .

# --- dashboard -----------------------------------------------------------------------------------------------
FROM node:22-alpine AS dashboard
WORKDIR /ui
COPY frontend/package.json frontend/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

# --- backend -------------------------------------------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /src
COPY backend/pom.xml ./
RUN --mount=type=cache,target=/root/.m2 mvn -q -B dependency:go-offline
COPY backend/src ./src
COPY --from=dashboard /ui/dist ./src/main/resources/static
# Not offline: dependency:go-offline misses some transitive artifacts (e.g. of the Anthropic SDK).
RUN --mount=type=cache,target=/root/.m2 mvn -q -B package -DskipTests \
    && cp "$(ls target/*.jar | grep -v -- '-plain' | head -1)" /patchproof.jar

# --- runtime -------------------------------------------------------------------------------------------------
FROM eclipse-temurin:21-jre-alpine
# git clones repositories; the docker CLI starts the throwaway containers that resolve and build them.
RUN apk add --no-cache git docker-cli
COPY --from=backend /patchproof.jar /app/patchproof.jar
ENV SPRING_PROFILES_ACTIVE=container
EXPOSE 8080
VOLUME ["/data"]
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=6 \
    CMD wget -qO- http://localhost:8080/actuator/health > /dev/null || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/patchproof.jar"]
