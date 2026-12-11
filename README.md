# Java object detection on images in Backblaze B2 with DJL

A long-running Java service that watches a capture prefix in a private Backblaze B2 bucket, runs a pinned
Apache-2.0 object detector on each new image with [DJL](https://github.com/deepjavalibrary/djl) and ONNX Runtime on CPU,
writes the detections next to the images, and gives a downstream consumer time-limited access to just the finished batch.
It stores its data in [Backblaze B2 Cloud Storage](https://www.backblaze.com/sign-up/ai-cloud-storage?utm_source=github&utm_medium=referral&utm_campaign=ai_artifacts&utm_content=b2ai-djl-capture-auto-labeling) through the official Java SDK (`b2-sdk-java`, native API).

## Quick start

You need JDK 21, a private B2 bucket and an application key limited to it with `listFiles`, `readFiles`, `writeFiles` and
`shareFiles` (for download authorization). The demo and tests never create or change buckets or keys.

```bash
git clone https://github.com/backblaze-b2-samples/djl-b2-capture-auto-labeling.git
cd djl-b2-capture-auto-labeling
cp .env.example .env   # then fill in your B2 values
make demo
```

`make setup` (run by `make demo`, needs `curl`) downloads the pinned model (82 MB) and verifies its SHA-256. The demo and tests then upload that model to your bucket, so expect **minutes** on a slow link: stage 1 prints a percentage every few seconds while it runs. Edit the placeholder values in `.env` before running.

## Expected output

Copied from a real run on Apple M4 Max (osx-arm64, CPU only); the repeated upload-percentage lines are abbreviated, and DJL also prints a few WARN/INFO lines to stderr (for example that CUDA is not supported, which is expected on CPU). Bucket, prefix and token never appear in it.

```text
stage 1/5: uploading the pinned model
uploading model.onnx (82 MB)
uploading model.onnx: 5%
[... one line every few seconds ...]
uploading model.onnx: 100%
downloading model.onnx (82 MB)
downloading model.onnx: 40%
[... one line every few seconds ...]
downloading model.onnx: 100%
stage 2/5: model verified (SHA-1 matches the pin); starting the worker
stage 3/5: uploading a batch (frames out of order, descriptor last)
uploaded frame 1/3
uploaded frame 2/3
uploaded frame 3/3
uploaded descriptor (batch sealed)
stage 4/5: waiting for the manifest
batch demo-batch: frame 1/3 bicycle -> 2 detection(s)
batch demo-batch: frame 2/3 car-park -> 11 detection(s)
batch demo-batch: frame 3/3 dog-on-dirt-road -> 1 detection(s)
batch demo-batch: manifest written (3 frames)
stage 5/5: handing off the batch to a key-less consumer
consumer verified 3 frame(s) and their detections into .local/demo-out (token lifetime 120s, never printed)
  bicycle: 2 detection(s)
  car-park: 11 detection(s)
  dog-on-dirt-road: 1 detection(s)
cleanup: removed 10 object(s) written by this run
```

## Clean up

The demo and tests write only under `create-sample/djl-b2-capture-auto-labeling/<nonce>/` and delete exactly the object
versions they wrote when they finish. `make clean` removes the local build, the model cache under `.local/cache` and the demo output; the downloaded model in `.local/model/` stays (delete it by hand to reclaim 82 MB).

## How it works

1. **Configure.** Settings come from `B2_*` variables or `.env`. `B2Store` creates the SDK client with the user agent
   `b2ai-djl-capture-auto-labeling`. The worker downloads the model object from B2 and checks its SHA-1 against the pin
   before DJL loads it; a changed model is refused.
2. **Capture.** A producer uploads frames to `capture/<batch>/frames/` in any order and uploads `descriptor.json`
   (expected frame ids and SHA-1s) last.
3. **Detect arrivals.** Each pass lists `capture/` with `fileNames` from the start of the prefix, so late arrivals that sort
   earlier are still found. `state/worker.json` records the last processed frame (informational: every pass rescans from the start) and the finished batch ids, written only after output is durable. Finished batches are skipped without listing their files.
   With `--webhook`, verified Event Notifications prompt an immediate pass through the same code.
4. **Infer.** Each frame is downloaded, checked against its stored SHA-1, run through RT-DETR on CPU, and written to
   `detections/<frame-id>.json` (classes, confidence, boxes, source identity, model SHA-1). Empty results are written explicitly.
   `detections/`, the descriptor, the manifest and state are never inference inputs.
5. **Finalize.** When every descriptor entry has a verified frame and a result, `manifest.json` is written last with checksums
   and the model identity. Output names are deterministic, so a restart between output and checkpoint repeats nothing.
6. **Hand off.** `handoff <batch>` asks B2 for a download authorization limited to `capture/<batch>/` and a short lifetime.
   The consumer downloads the batch with that token and verifies every checksum, without an application key.

To check the results by eye, `make annotate` draws every detected box and label on the demo's frames and writes PNGs to
`.local/demo-out/annotated/` (it reads the batch the demo downloaded and never touches B2).

Commands: `./gradlew run --args=worker` (add `--once` for a single pass, or `--webhook` for the optional webhook), `--args="upload-model"`, `--args="upload-batch <id> <dir>"`,
`--args="handoff <id> [seconds]"`, `--args="consume <grant.json> <out-dir>"`, `--args=demo`, `--args=annotate`.

## Verified here

Run on 2026-12-09, Apple M4 Max, osx-arm64, JDK 21 (Temurin 21.0.13), Gradle 9.9.3, DJL 0.40.0 with ONNX Runtime 1.21.1 CPU,
b2-sdk-core and b2-sdk-httpclient 6.5.0, against a private B2 bucket with real inference and no mocks. Commands: `make test`
(and `B2_WEBHOOK_TESTS=1 make test`) and `make demo`; the demo stage timings depend on your upload speed (minutes for the 82 MB model).
`make test` covers: real detections on three fixtures (bicycle, dog, cars), an explicit empty result, model SHA-1
rejection, out-of-order frames with the manifest written last, manifest checksums and identities, restart between output and
checkpoint without rewriting a finished result, a descriptor mismatch refused, and token downloads that reject another batch,
the model and state objects, and an expired token. It also covers a malformed descriptor and a corrupt state object, which are
skipped or reset without stopping the service.

Optional webhook: `B2_WEBHOOK_TESTS=1 make test` checks valid, tampered and duplicate deliveries with a locally signed throwaway
secret. **It has not been validated against real B2 Event Notifications**; that needs an account with them enabled, an HTTPS
endpoint and a signing secret, and is not claimed here.

Human review still to be recorded: a spot check of boxes and classes on the fixtures, and review of the batch-completion and
recovery logic. No performance figures are claimed.

## When to use it

- A JVM backend (Spring or Quarkus style, not required) has to label images as they land in B2.
- Another service should read one finished batch for a limited time without receiving an application key.
- You want a pinned model and a manifest that proves which model produced which results.

## When not to use it

- Python batch labeling on GPUs, or foundation-model labeling and distillation: see the related Ray Data and Autodistill samples.
- Many workers on one state prefix: coordination is out of scope (one worker per state prefix).
- Large frames or models beyond the small-file upload limits: this sample never uses large-file upload or resume.

## Limits

- One worker per state prefix; polling is the default and webhooks are optional and unproven against real events here.
- A batch that fails for its own reasons (a frame that does not match its SHA-1, a bad descriptor) is logged and skipped while the service keeps serving other batches; B2 errors are retried with backoff. The finished-batch list in `state/worker.json` grows with history; prune it by hand if you retire old batches.
- Frames are `.jpg` or `.png`, at most 25 MB and 50 megapixels; two frames in a batch may not share a file name stem.
- `state/worker.json` is rewritten once per batch pass, so B2 keeps a version of it each time; add a lifecycle rule if that matters to you.
- Each pass lists the batch folders under `capture/`, so the per-pass cost grows slowly with the number of batches kept in place.
- Detection uses COCO's 80 classes at threshold 0.5.
- The consumer download is the one plain HTTPS call outside the SDK, because the SDK cannot attach a download authorization to `downloadByName`.
- No pricing, egress or performance claims.

## FAQ

**Does the consumer get my application key?** No. It gets a token for one batch prefix that expires; the model and state objects are outside it.

**Why polling by default?** Event Notifications are not enabled on every account. Polling works everywhere.

**Why is the model checked by SHA-1?** B2 reports SHA-1 for each object, and the manifest records the pinned identity of the model behind every result.

## License

MIT, see [LICENSE](LICENSE). Third-party components, all permitting commercial use:

- DJL (Apache-2.0), ONNX Runtime (MIT), `b2-sdk-java` (MIT), Gson (Apache-2.0).
- Detector: RT-DETR r18vd, from `PekingU/rtdetr_r18vd` (Apache-2.0), as the community ONNX export `onnx-community/rtdetr_r18vd`
  at revision `f2bee7444f4c29003df7e9ef07c4c1c6632eca6f`, SHA-256 `11843b02455cc24009aed24d4c40db721b1093be5ccd6bbe7b9c441abb1d0558`,
  SHA-1 `836f37201b5f00bee72b1901329dc7c89fc1183f`. The export repository carries no license of its own; it states the base model above.
- Fixtures (CC0, Wikimedia Commons, 960 px thumbnails): `dog-on-dirt-road.jpg` from "File:Dog on dirt road.jpg" (Arlo Barnes),
  `bicycle.jpg` from "File:Bicycle 02.jpg" (Shams948), `car-park.jpg` from "File:Peel Street car park York Oct26 01.jpg" (Malcolmxl5).
