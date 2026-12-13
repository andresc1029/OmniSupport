import type { Request, RequestHandler, Response } from "express";

export type OutboxWakeEvent = {
  name: "omnisupport/outbox.ready";
  data: { outboxId: string };
};

export function createOutboxWakeHandler(
  isAuthorized: (suppliedKey: string | undefined) => boolean,
  send: (event: OutboxWakeEvent) => Promise<unknown>
): RequestHandler {
  return async (request: Request, response: Response) => {
    if (!isAuthorized(request.header("x-worker-key"))) {
      response.status(401).json({ error: "Invalid worker credentials." });
      return;
    }

    const body = request.body as { outboxId?: unknown } | undefined;
    const outboxId = body?.outboxId;
    if (typeof outboxId !== "string"
      || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(outboxId)) {
      response.status(400).json({ error: "A valid outboxId is required." });
      return;
    }

    try {
      await send({ name: "omnisupport/outbox.ready", data: { outboxId } });
      response.status(202).json({ accepted: true });
    } catch (error) {
      console.error(JSON.stringify({
        event: "outbox.wake_enqueue_failed",
        outboxId,
        error: error instanceof Error ? error.name : "UnknownError"
      }));
      response.status(502).json({ error: "Outbox wake could not be queued." });
    }
  };
}
