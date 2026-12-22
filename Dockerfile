FROM golang:1.24-alpine AS builder
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/peerbanhelper ./cmd/pbh

FROM gcr.io/distroless/static-debian12:nonroot
WORKDIR /app
COPY --from=builder /out/peerbanhelper /app/peerbanhelper
VOLUME ["/app/data"]
EXPOSE 9898
ENTRYPOINT ["/app/peerbanhelper", "-data", "/app/data"]
