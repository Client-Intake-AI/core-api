# Deploying core-api to the test server

Test server: a DigitalOcean Droplet running Docker Compose in `/opt/core-api`.

Replace `<user>`, `<server-ip>`, and `<api-host>` below with the real values. This repo is public, so never commit them here.

## When to rebuild

| You changed | What to do |
| -- | -- |
| Kotlin code, dependencies, resources, or a Liquibase changeset | Rebuild and ship the image (below) |
| A value in `/opt/core-api/.env` | No rebuild. Run `docker compose up -d --force-recreate api worker` on the server |
| Nothing (just restart) | `docker compose restart api worker` |

## Rebuild and ship

Run from the repo root on your Mac. The server is `linux/amd64`, so always build for that platform, even on Apple Silicon.

```bash
# 1. Build
./gradlew buildLayers dockerfile
docker buildx build --platform linux/amd64 -t core-api:latest --load build/docker/main

# 2. Keep the current image for rollback, then send the new one
ssh <user>@<server-ip> 'docker tag core-api:latest core-api:previous'
docker save core-api:latest | gzip | ssh <user>@<server-ip> 'gunzip | docker load'

# 3. Restart. Compose runs `migrate` first, then recreates api and worker on the new image
ssh <user>@<server-ip> 'cd /opt/core-api && docker compose up -d && docker compose logs --tail=30 migrate api'
```

## Check it worked

```bash
curl https://<api-host>/health
```

In the logs, `migrate` should print `Database migrated`, and `api` should print `Startup completed`.

## Roll back

```bash
ssh <user>@<server-ip> 'docker tag core-api:previous core-api:latest && cd /opt/core-api && docker compose up -d --force-recreate api worker'
```

Migrations only go forward. If the bad release added a changeset, the old image still runs against the new schema. Fix forward with a new changeset instead of editing the merged one.

## Notes

- Never commit `.env` or the Firebase service account key. Secrets live only in `/opt/core-api/.env` on the server.
- Use made-up data only.
- Shipping takes a few minutes, because the whole image goes over SSH.
