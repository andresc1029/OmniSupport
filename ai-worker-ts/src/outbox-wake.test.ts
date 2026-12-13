import assert from "node:assert/strict";
import { createServer } from "node:http";
import express from "express";
import test from "node:test";
import { createOutboxWakeHandler, type OutboxWakeEvent } from "./outbox-wake.js";

const outboxId = "00000000-0000-4000-8000-000000000001";

async function withWakeServer(
  send: (event: OutboxWakeEvent) => Promise<unknown>,
  run: (url: string) => Promise<void>
): Promise<void> {
  const app = express();
  app.use(express.json());
  app.post("/internal/outbox/wake", createOutboxWakeHandler(
    (suppliedKey) => suppliedKey === "worker-key",
    send
  ));
  const server = createServer(app);
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  if (!address || typeof address === "string") {
    server.close();
    throw new Error("Unable to start the outbox wake test server.");
  }

  try {
    await run(`http://127.0.0.1:${address.port}/internal/outbox/wake`);
  } finally {
    await new Promise<void>((resolve, reject) => {
      server.close((error) => error ? reject(error) : resolve());
    });
  }
}

test("outbox wake endpoint authenticates before enqueueing an event", async () => {
  let sends = 0;
  await withWakeServer(async () => { sends++; }, async (url) => {
    const response = await fetch(url, {
      method: "POST",
      headers: { "content-type": "application/json", "x-worker-key": "wrong-key" },
      body: JSON.stringify({ outboxId })
    });
    assert.equal(response.status, 401);
  });
  assert.equal(sends, 0);
});

test("duplicate outbox wake events are accepted with the same idempotent identifier", async () => {
  const events: OutboxWakeEvent[] = [];
  await withWakeServer(async (event) => { events.push(event); }, async (url) => {
    for (let attempt = 0; attempt < 2; attempt++) {
      const response = await fetch(url, {
        method: "POST",
        headers: { "content-type": "application/json", "x-worker-key": "worker-key" },
        body: JSON.stringify({ outboxId })
      });
      assert.equal(response.status, 202);
    }
  });
  assert.deepEqual(events, [
    { name: "omnisupport/outbox.ready", data: { outboxId } },
    { name: "omnisupport/outbox.ready", data: { outboxId } }
  ]);
});

test("outbox wake endpoint rejects malformed identifiers", async () => {
  let sends = 0;
  await withWakeServer(async () => { sends++; }, async (url) => {
    const response = await fetch(url, {
      method: "POST",
      headers: { "content-type": "application/json", "x-worker-key": "worker-key" },
      body: JSON.stringify({ outboxId: "not-an-id" })
    });
    assert.equal(response.status, 400);
  });
  assert.equal(sends, 0);
});

test("outbox wake endpoint reports Inngest enqueue failures for cron recovery", async () => {
  await withWakeServer(async () => {
    throw new Error("Inngest unavailable");
  }, async (url) => {
    const response = await fetch(url, {
      method: "POST",
      headers: { "content-type": "application/json", "x-worker-key": "worker-key" },
      body: JSON.stringify({ outboxId })
    });
    assert.equal(response.status, 502);
  });
});
