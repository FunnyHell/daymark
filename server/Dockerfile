# Daymark sync server: one static Go binary in a minimal image.
FROM golang:1.22-alpine AS build
WORKDIR /src
COPY go.mod ./
COPY cmd ./cmd
COPY internal ./internal
ARG APP_VERSION=dev
RUN CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -X main.version=${APP_VERSION}" -o /out/daymark-server ./cmd/daymark-server

FROM alpine:3.20
RUN apk add --no-cache ca-certificates tzdata wget \
 && adduser -D -u 1000 daymark && mkdir /data && chown daymark /data
COPY --from=build /out/daymark-server /usr/local/bin/daymark-server
USER daymark
ENV DATA_DIR=/data LISTEN=:8080
VOLUME ["/data"]
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s --start-period=5s CMD wget -qO- http://127.0.0.1:8080/healthz || exit 1
ENTRYPOINT ["daymark-server"]
