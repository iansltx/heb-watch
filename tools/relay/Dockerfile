FROM node:22-bookworm-slim

# Chromium + fonts: the relay drives a real browser session (Imperva's sensor
# challenge only passes with one, and a headless Chromium works fine with the
# stealth tweaks relay.js applies).
RUN apt-get update && apt-get install -y --no-install-recommends \
      chromium fonts-liberation ca-certificates dumb-init \
    && rm -rf /var/lib/apt/lists/*

ENV PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1 \
    CHROME_PATH=/usr/bin/chromium \
    HOST=0.0.0.0 \
    PROFILE_DIR=/data/profile \
    NO_SANDBOX=1

WORKDIR /app
COPY package.json ./
RUN npm install --no-audit --no-fund
COPY relay.js ./

RUN mkdir -p /data/profile
VOLUME /data

EXPOSE 8917
ENTRYPOINT ["dumb-init", "--"]
CMD ["node", "relay.js", "8917"]