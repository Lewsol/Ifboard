FROM golang:1.26-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -o /relay . && mkdir -p /volumes/data
# SQLite 对大文件分组排序时需要可写的临时目录。
RUN mkdir /volumes/tmp

FROM scratch
COPY --from=build /relay /relay
COPY --from=build --chown=65532:65532 /volumes/ /
USER 65532:65532
ENTRYPOINT ["/relay", "-listen", ":8080", "-db", "/data/relay.db"]
