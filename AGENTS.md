# AGENTS.md

Canonical instructions for AI coding agents and people working on `djl-b2-capture-auto-labeling`.
`CLAUDE.md` only points here.

## What this is

A Java worker that watches a capture prefix in a private Backblaze B2 bucket, runs a pinned
RT-DETR object detector (DJL + ONNX Runtime, CPU) on each new frame, writes the detections next
to the images, writes a manifest last when the producer's batch descriptor is satisfied, and
hands a finished batch to a downstream consumer with a prefix-scoped, time-limited download token.

- Entrypoints: `Cli` (all commands), `Worker` (polling, inference, manifest), `Handoff` and `Consumer` (token download).
- Extension points: swap the model by changing `B2_MODEL_NAME` / `B2_MODEL_SHA1` and the decoder in `Detector`;
  add a new arrival signal by calling `Worker.hint` (the optional `Webhook` does this); the worker needs no Spring or Quarkus.

## Commands

| Purpose | Command | Needs B2 credentials |
|---|---|---|
| Setup (downloads and verifies the pinned model into `.local/model/`) | `make setup` | No |
| Tests (detector, then real-B2 pipeline, handoff, restart) | `make test` | Yes (the detector tests alone need none) |
| Opt-in webhook signature test | `B2_WEBHOOK_TESTS=1 make test` | Yes |
| Demo against real B2 | `make demo` | Yes |
| Draw the detected boxes on the demo's frames into `.local/demo-out/annotated/` (no B2) | `make annotate` | No |
| Run the worker | `./gradlew run --args=worker` | Yes |
| Cleanup of local files | `make clean` | No |

Requires JDK 21 (`JAVA_HOME`) and Gradle (the `./gradlew` wrapper downloads its own).

## B2 integration

- `b2-sdk-java` 6.5.0 (native API; not S3) is the only B2 client. Every client is created in
  `B2Store` with the user agent `b2ai-djl-capture-auto-labeling` (`Config.USER_AGENT`); `UserAgentTest` fails if that is lost.
- The one call outside the SDK is `Consumer`'s GET with a download token in the `Authorization` header: the SDK cannot attach
  a download authorization to `downloadByName`, and the consumer has no application key to build a client with.
- Configuration comes only from the environment or `.env`, under `B2_APPLICATION_KEY_ID`, `B2_APPLICATION_KEY`,
  `B2_BUCKET_NAME`, `B2_REGION` and `B2_PUBLIC_URL_BASE` (declared, unused), plus the optional settings in `.env.example`.
- The demo and tests write and list only under `create-sample/djl-b2-capture-auto-labeling/<nonce>/`, with a new nonce per run,
  and delete only the exact object versions they wrote. Normal use writes under `B2_WORK_PREFIX` (default: bucket root):
  `capture/<batch>/frames|detections`, `capture/<batch>/descriptor.json`, `capture/<batch>/manifest.json`, `state/worker.json`,
  and the model object. No bucket, lifecycle, CORS or key changes; capture and model objects are never overwritten or deleted by the worker.
- Keep small objects small: use `uploadSmallFile` only. Do not depend on large-file resume (broken in SDK 6.1.1 to 6.5.0).

## Conventions

- Credentials, bucket names, account and bucket ids, tokens and signed URLs never reach output, logs or commits.
  `.env` and `.local/` stay gitignored. The handoff command is the only place a token is printed.
- Detection and manifest output is deterministic (no timestamps), so replay after a crash is idempotent.
- Run one worker per state prefix.
- Operations that take noticeable time print counts or a percentage every few seconds (frames, stages, uploads of 1 MB or more).
- The worker service must stay up: per-batch failures are logged and skipped, B2 errors back off and retry; only start-up errors exit.
- `Annotator` (the `annotate` command) is for a person to check results by eye; it reads a downloaded batch and never touches B2.
- `B2Store.trackWrites()` is for the demo and tests only; a long-running service must not retain every upload.
- Errors are one short line with a distinct exit code: 2 configuration, 3 model, 4 B2, 5 batch, 6 token.
- The model SHA-1 is verified before DJL loads it. Never use Ultralytics YOLO or RT-DETR packages (AGPL).
