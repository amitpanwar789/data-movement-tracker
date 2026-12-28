FROM golang:1.27-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/app .

FROM alpine:3
RUN adduser -D -u 10001 app
USER app
COPY --from=build /out/app /usr/local/bin/s3-connector
ENTRYPOINT ["s3-connector"]
