FROM alpine:3.22
RUN apk add --no-cache wireguard-tools iptables python3
COPY start.sh control.py issue.py /opt/ice/
WORKDIR /data
ENTRYPOINT ["sh","/opt/ice/start.sh"]
