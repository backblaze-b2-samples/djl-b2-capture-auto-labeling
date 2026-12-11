package com.backblaze.labs.capture;

import java.nio.file.Path;

/** Command line entry point. Exit codes: 0 ok, 1 unexpected, 2 configuration, 3 model, 4 B2, 5 batch, 6 token. */
public final class Cli {
    private static final String USAGE = """
        usage: capture <command>
          upload-model [file]                 upload the pinned model (default .local/model/model.onnx)
          upload-batch <batch-id> <dir>       upload frames, then the batch descriptor last
          worker [--once] [--webhook]         run the detector worker (continuously unless --once)
          handoff <batch-id> [seconds]        print a time-limited, batch-scoped download grant as JSON
          consume <grant.json> <out-dir>      download a finished batch with a grant, verifying checksums
          demo [frames-dir]                   finite end-to-end run under an isolated prefix
          annotate [results-dir] [out-dir]    draw the detected boxes on a downloaded batch's frames (no B2; default .local/demo-out)
        """;

    private static volatile boolean shuttingDown;

    private Cli() {}

    public static void main(String[] a) {
        try {
            int code = run(a);
            if (!shuttingDown) System.exit(code);
        } catch (CaptureException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(e.exitCode());
        } catch (Exception e) {
            System.err.println("unexpected error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.exit(1);
        }
    }

    static int run(String[] a) throws Exception {
        if (a.length == 0) { System.err.print(USAGE); return 2; }
        switch (a[0]) {
            case "upload-model": {
                Config c = Config.load();
                try (B2Store s = new B2Store(c)) {
                    System.out.println("uploading the model (about 82 MB; progress prints every few seconds)");
                    Producer.uploadModel(c, s, Path.of(a.length > 1 ? a[1] : ".local/model/model.onnx"));
                    System.out.println("model uploaded and pinned by SHA-1");
                }
                return 0;
            }
            case "upload-batch": {
                if (a.length < 3) { System.err.print(USAGE); return 2; }
                Config c = Config.load();
                try (B2Store s = new B2Store(c)) {
                    System.out.println(Producer.uploadBatch(c, s, a[1], Path.of(a[2]), System.out) + " frame(s) uploaded");
                }
                return 0;
            }
            case "worker": {
                Config c = Config.load();
                boolean once = false, webhook = false;
                for (int i = 1; i < a.length; i++) { once |= a[i].equals("--once"); webhook |= a[i].equals("--webhook"); }
                try (B2Store s = new B2Store(c)) {
                    Path dir = ModelLoader.ensure(c, s);
                    System.out.println("model verified; loading it");
                    try (Detector d = new Detector(dir, c.threshold)) {
                        Worker w = new Worker(c, s, d, System.out);
                        if (once) { System.out.println("pass done, " + w.runPass() + " frame(s) processed"); return 0; }
                        Webhook hook = null;
                        if (webhook) {
                            if (c.webhookSecret.isEmpty()) throw new CaptureException(CaptureException.CONFIG, "B2_WEBHOOK_SECRET is required with --webhook");
                            hook = new Webhook(c.webhookPort, c.webhookSecret, w::hint, System.out);
                            hook.start();
                            System.out.println("webhook listening on 127.0.0.1:" + hook.port() + "/b2-events (put TLS in front of it)");
                        }
                        Thread main = Thread.currentThread();
                        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                            shuttingDown = true;
                            w.stop();
                            try { main.join(15_000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                        }));
                        System.out.println("worker running; polling every " + c.pollSeconds + "s (Ctrl-C to stop)");
                        w.runForever();
                        if (hook != null) hook.close();
                    }
                }
                return 0;
            }
            case "handoff": {
                if (a.length < 2) { System.err.print(USAGE); return 2; }
                Config c = Config.load();
                int secs;
                try { secs = a.length > 2 ? Integer.parseInt(a[2]) : 600; }
                catch (NumberFormatException e) { throw new CaptureException(CaptureException.CONFIG, "token lifetime must be a whole number of seconds"); }
                try (B2Store s = new B2Store(c)) {
                    Handoff.Grant g = Handoff.issue(c, s, a[1], secs);
                    System.out.println(new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(g));
                }
                return 0;
            }
            case "consume": {
                if (a.length < 3) { System.err.print(USAGE); return 2; }
                Handoff.Grant g;
                try {
                    g = new com.google.gson.Gson().fromJson(java.nio.file.Files.readString(Path.of(a[1])), Handoff.Grant.class);
                } catch (java.io.IOException | com.google.gson.JsonParseException e) {
                    throw new CaptureException(CaptureException.CONFIG, "cannot read a grant from " + a[1]);
                }
                if (g == null) throw new CaptureException(CaptureException.CONFIG, "the grant file is empty");
                System.out.println(new Consumer().fetch(g, Path.of(a[2])) + " frame(s) downloaded and verified");
                return 0;
            }
            case "annotate": {
                Path in = Path.of(a.length > 1 ? a[1] : ".local/demo-out");
                Path outDir = Path.of(a.length > 2 ? a[2] : ".local/demo-out/annotated");
                int n = Annotator.run(in, outDir, System.out);
                System.out.println(n + " annotated image(s) written to " + outDir);
                return 0;
            }
            case "demo": {
                Config c = Config.load();
                Demo.run(c, Path.of(".local/model/model.onnx"), Path.of(a.length > 1 ? a[1] : "fixtures"), Path.of(".local/demo-out"), System.out);
                return 0;
            }
            default:
                System.err.print(USAGE);
                return 2;
        }
    }
}
