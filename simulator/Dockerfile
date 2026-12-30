FROM golang:1.27-alpine AS build
WORKDIR /src
COPY go.mod ./
COPY *.go ./
COPY samples samples
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/app .

FROM alpine:3
# No USER here: the program starts as root and then switches to the user who owns the mounted
# folder, so that the files it writes there belong to you. See dropuser_linux.go.
COPY --from=build /out/app /usr/local/bin/simulator
EXPOSE 8083
ENTRYPOINT ["simulator"]
