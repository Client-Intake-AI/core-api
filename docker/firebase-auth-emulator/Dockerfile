# Firebase Auth emulator for local runs (compose.yaml) and integration tests (Testcontainers).
# Built from the official firebase-tools npm package rather than a third-party image. Auth needs no Java.
FROM node:22-alpine
RUN npm install --global --no-fund --no-audit firebase-tools@15.38.1
WORKDIR /emulator
COPY firebase.json .
EXPOSE 9099
# demo-* project IDs never reach real Firebase services.
CMD ["firebase", "emulators:start", "--only", "auth", "--project", "demo-core-api"]
