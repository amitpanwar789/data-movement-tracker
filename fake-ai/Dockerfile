FROM golang:1.27-alpine AS build
WORKDIR /src
COPY go.mod ./
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/app .

FROM alpine:3
RUN adduser -D -u 10001 app
USER app
COPY --from=build /out/app /usr/local/bin/fake-ai
EXPOSE 8082
ENTRYPOINT ["fake-ai"]
