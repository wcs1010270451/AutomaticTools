FROM registry-1.docker.io/library/node:22-alpine AS admin-builder

WORKDIR /src/admin

COPY admin/package.json admin/package-lock.json ./
RUN npm ci

COPY admin/ ./
RUN npm run build

# Reject an APK paired with an old update manifest before tagging the image.
RUN --mount=type=bind,source=downloads,target=/downloads node -e "\
    const update = require('/downloads/android-update.json'); \
    const apk = require('node:fs').readFileSync('/downloads/AutomaticTools-Android.apk'); \
    const sha = require('node:crypto').createHash('sha256').update(apk).digest('hex'); \
    if (sha !== update.sha256 || apk.length !== update.size) throw Error('APK and android-update.json do not match');"

FROM registry-1.docker.io/library/nginx:1.28-alpine

COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY index/ /usr/share/nginx/html/index/
COPY downloads/ /usr/share/nginx/html/index/downloads/
COPY --from=admin-builder /src/admin/dist/ /usr/share/nginx/html/admin/

EXPOSE 80 8080
