FROM node:24-alpine AS build
WORKDIR /build
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build

FROM nginx:1.28-alpine
ENV NGINX_ENVSUBST_FILTER=^PAPERLY_NGINX_ \
    PAPERLY_NGINX_LOGIN_HOST=backend \
    PAPERLY_NGINX_LOGIN_UPSTREAM=paperly-backend \
    PAPERLY_NGINX_BOOKING_RATE=500 \
    PAPERLY_NGINX_BOOKING_BURST=2499 \
    PAPERLY_NGINX_BOOKING_DELAY_AFTER=199
COPY nginx-main.conf /etc/nginx/nginx.conf
COPY nginx.conf /etc/nginx/templates/default.conf.template
COPY --from=build /build/dist /usr/share/nginx/html
EXPOSE 80
