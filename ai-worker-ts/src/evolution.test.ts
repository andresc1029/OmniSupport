import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import test from "node:test";
import {
  buildAiReplyPersistenceRequest,
  loadEvolutionInstances,
  isEvolutionWebhookAuthorized,
  normalizeChatNumber,
  normalizeEvolutionRecipient,
  normalizeEvolutionWebhook,
  requiresEvolution,
  sendEvolutionText
} from "./evolution.js";
import { drainOutbox, type ClaimedOutbox } from "./outbox.js";

const validPayload = {
  event: "messages.upsert",
  instance: "main",
  data: {
    key: {
      id: "wamid-123",
      fromMe: false,
      remoteJid: "5215512345678@s.whatsapp.net"
    },
    pushName: "Cliente",
    messageType: "conversation",
    message: { conversation: "  Hola,\nÂ¿cÃ³mo estÃ¡n?  " }
  }
};

test("normalizes a valid Evolution text message", () => {
  const result = normalizeEvolutionWebhook(validPayload);
  assert.ok(result);
  assert.equal(result.instanceName, "main");
  assert.equal(result.externalId, "5215512345678@s.whatsapp.net");
  assert.equal(result.recipientId, "5215512345678");
  assert.equal(result.externalMessageId, "wamid-123");
  assert.equal(result.contactName, "Cliente");
  assert.equal(result.content, "Hola,\nÂ¿cÃ³mo estÃ¡n?");
});


test("preserves a LID as conversation identity and recipient without a phone alternate", () => {
  const result = normalizeEvolutionWebhook({
    ...validPayload,
    sender: "573000000000@s.whatsapp.net",
    data: {
      ...validPayload.data,
      key: {
        ...validPayload.data.key,
        remoteJid: "112755893895354@lid",
        remoteJidAlt: undefined
      }
    }
  });

  assert.ok(result);
  assert.equal(result.externalId, "112755893895354@lid");
  assert.equal(result.recipientId, "112755893895354@lid");
});

test("uses a valid remoteJidAlt as recipient but preserves the original LID", () => {
  const result = normalizeEvolutionWebhook({
    ...validPayload,
    sender: "573000000001@s.whatsapp.net",
    data: {
      ...validPayload.data,
      key: {
        ...validPayload.data.key,
        remoteJid: "112755893895354@lid",
        remoteJidAlt: "573000000002@s.whatsapp.net"
      }
    }
  });

  assert.ok(result);
  assert.equal(result.externalId, "112755893895354@lid");
  assert.equal(result.recipientId, "573000000002");
});

test("keeps the primary phone JID when the webhook also includes an alternate", () => {
  const result = normalizeEvolutionWebhook({
    ...validPayload,
    data: {
      ...validPayload.data,
      key: {
        ...validPayload.data.key,
        remoteJidAlt: "15551234567@c.us"
      }
    }
  });

  assert.ok(result);
  assert.equal(result.externalId, "5215512345678@s.whatsapp.net");
  assert.equal(result.recipientId, "5215512345678");
});

test("falls back to the original LID when remoteJidAlt is not a valid phone JID", () => {
  const result = normalizeEvolutionWebhook({
    ...validPayload,
    data: {
      ...validPayload.data,
      key: {
        ...validPayload.data.key,
        remoteJid: "112755893895354@lid",
        remoteJidAlt: "573000000002@lid"
      }
    }
  });

  assert.ok(result);
  assert.equal(result.externalId, "112755893895354@lid");
  assert.equal(result.recipientId, "112755893895354@lid");
});

test("normalizes @c.us chats and rejects unsupported recipient domains", () => {
  const cUsResult = normalizeEvolutionWebhook({
    ...validPayload,
    data: {
      ...validPayload.data,
      key: { ...validPayload.data.key, remoteJid: "15551234567@c.us" }
    }
  });
  assert.ok(cUsResult);
  assert.equal(cUsResult.externalId, "15551234567@c.us");
  assert.equal(cUsResult.recipientId, "15551234567");

  assert.equal(normalizeEvolutionWebhook({
    ...validPayload,
    data: {
      ...validPayload.data,
      key: { ...validPayload.data.key, remoteJid: "opaque@unknown" }
    }
  }), null);
});

test("persists an AI reply even if the WhatsApp recipient cannot be resolved", () => {
  const request = buildAiReplyPersistenceRequest({
    reply: "Respuesta generada",
    channel: "whatsapp",
    externalId: "opaque@unknown",
    instanceName: "main",
    deliveryKey: "ai:org:whatsapp:main:message-1"
  });

  assert.deepEqual(request, {
    content: "Respuesta generada",
    deliveryKey: "ai:org:whatsapp:main:message-1",
    destinationInstance: "main"
  });
});

test("uses the supplied phone or exact LID, never infers a phone number", () => {
  assert.equal(normalizeEvolutionRecipient("5215512345678@s.whatsapp.net"), "5215512345678");
  assert.equal(normalizeEvolutionRecipient("15551234567@c.us"), "15551234567");
  assert.equal(normalizeEvolutionRecipient("112755893895354@lid"), "112755893895354@lid");
  assert.equal(normalizeEvolutionRecipient("112755893895354@unknown"), null);
});

test("sends a LID unchanged through Evolution's number field", async (context) => {
  let body: Record<string, unknown> | undefined;
  context.mock.method(globalThis, "fetch", async (
    _input: Parameters<typeof fetch>[0],
    init?: Parameters<typeof fetch>[1]
  ) => {
    body = JSON.parse(String(init?.body)) as Record<string, unknown>;
    return new Response(null, { status: 201 });
  });

  const result = await sendEvolutionText({
    organizationId: "00000000-0000-4000-8000-000000000001",
    instanceName: "main",
    baseUrl: "http://localhost:8081",
    apiKey: "test-key"
  }, "112755893895354@lid", "Respuesta");

  assert.deepEqual(result, { ok: true });
  assert.deepEqual(body, {
    number: "112755893895354@lid",
    text: "Respuesta"
  });
});

test("does not send an invalid recipient to Evolution", async (context) => {
  let calls = 0;
  context.mock.method(globalThis, "fetch", async () => {
    calls++;
    return new Response(null, { status: 201 });
  });

  const result = await sendEvolutionText({
    organizationId: "00000000-0000-4000-8000-000000000001",
    instanceName: "main",
    baseUrl: "http://localhost:8081",
    apiKey: "test-key"
  }, "opaque@unknown", "Respuesta");

  assert.deepEqual(result, {
    ok: false,
    error: "Evolution recipient identifier is invalid."
  });
  assert.equal(calls, 0);
});

test("keeps the generated reply when Evolution rejects delivery to its exact LID", async (context) => {
  const persistenceRequest = buildAiReplyPersistenceRequest({
    reply: "Respuesta conservada",
    channel: "whatsapp",
    externalId: "112755893895354@lid",
    recipientId: "112755893895354@lid",
    instanceName: "main",
    deliveryKey: "ai:org:whatsapp:main:message-lid"
  });
  let sentRecipient: unknown;
  context.mock.method(globalThis, "fetch", async (
    _input: Parameters<typeof fetch>[0],
    init?: Parameters<typeof fetch>[1]
  ) => {
    const body = JSON.parse(String(init?.body)) as Record<string, unknown>;
    sentRecipient = body.number;
    return new Response(JSON.stringify({
      status: 400,
      error: "Bad Request",
      response: { message: [{ jid: "112755893895354@s.whatsapp.net", exists: false }] }
    }), { status: 400 });
  });

  const delivery: ClaimedOutbox = {
    id: "outbox-lid",
    destination_instance: "main",
    destination_number: persistenceRequest.destinationNumber ?? "",
    payload_text: persistenceRequest.content,
    lease_token: "lease-lid"
  };
  let failure: string | undefined;
  let confirmed = false;
  await drainOutbox({
    claim: async () => delivery,
    authorize: async () => true,
    send: (item) => sendEvolutionText({
      organizationId: "00000000-0000-4000-8000-000000000001",
      instanceName: "main",
      baseUrl: "http://localhost:8081",
      apiKey: "test-key"
    }, item.destination_number, item.payload_text),
    confirm: async () => {
      confirmed = true;
    },
    fail: async (_item, error) => {
      failure = error;
    }
  }, 1);

  assert.equal(persistenceRequest.content, "Respuesta conservada");
  assert.equal(delivery.payload_text, "Respuesta conservada");
  assert.equal(sentRecipient, "112755893895354@lid");
  assert.equal(confirmed, false);
  assert.match(failure ?? "", /HTTP 400/);
});
test("ignores fromMe and unsupported events", () => {
  assert.equal(normalizeEvolutionWebhook({
    ...validPayload,
    data: { ...validPayload.data, key: { ...validPayload.data.key, fromMe: true } }
  }), null);
  assert.equal(normalizeEvolutionWebhook({ ...validPayload, event: "messages.update" }), null);
});

test("ignores messages without text and group or status chats", () => {
  assert.equal(normalizeEvolutionWebhook({
    ...validPayload,
    data: { ...validPayload.data, message: { imageMessage: {} }, messageType: "imageMessage" }
  }), null);
  assert.equal(normalizeEvolutionWebhook({
    ...validPayload,
    data: {
      ...validPayload.data,
      key: { ...validPayload.data.key, remoteJid: "123@g.us" }
    }
  }), null);
  assert.equal(normalizeEvolutionWebhook({
    ...validPayload,
    data: {
      ...validPayload.data,
      key: { ...validPayload.data.key, remoteJid: "status@broadcast" }
    }
  }), null);
});

test("loads instance mapping and normalizes JID and phone chat identifiers", () => {
  const instances = loadEvolutionInstances({
    EVOLUTION_INSTANCES: JSON.stringify([{
      organizationId: "00000000-0000-4000-8000-000000000001",
      instanceName: "main",
      baseUrl: "http://localhost:8081/",
      apiKey: "test-key"
    }])
  });
  assert.equal(instances[0].baseUrl, "http://localhost:8081");
  assert.equal(normalizeChatNumber("5215512345678@s.whatsapp.net"), "5215512345678");
  assert.equal(normalizeChatNumber("+52 55 1234 5678"), "525512345678");
});

test("requires explicit Evolution webhook authentication and ignores body apikey", () => {
  assert.equal(isEvolutionWebhookAuthorized(undefined, "configured-secret"), false);
  assert.equal(isEvolutionWebhookAuthorized("wrong-secret", "configured-secret"), false);
  assert.equal(isEvolutionWebhookAuthorized("configured-secret", "configured-secret"), true);
  assert.equal(isEvolutionWebhookAuthorized("configured-secret", ""), false);
});

test("routes only WhatsApp channels through Evolution", () => {
  assert.equal(requiresEvolution("whatsapp"), true);
  assert.equal(requiresEvolution("WhatsApp"), true);
  assert.equal(requiresEvolution("web"), false);
  assert.equal(requiresEvolution("email"), false);
});

test("recovers durable pending work after a processor restart", async () => {
  const delivery: ClaimedOutbox = {
    id: "outbox-1",
    destination_instance: "main",
    destination_number: "15551234567",
    payload_text: "Respuesta",
    lease_token: "lease-1"
  };
  let state: "pending" | "sending" | "delivered" | "failed" = "pending";
  let sends = 0;
  const createProcessor = (firstSendFails: boolean) => ({
    claim: async () => {
      if (state !== "pending") return null;
      state = "sending";
      return delivery;
    },
    authorize: async () => true,
    send: async () => {
      sends++;
      return firstSendFails && sends === 1
        ? { ok: false, error: "Evolution returned HTTP 503." }
        : { ok: true };
    },
    confirm: async () => {
      state = "delivered";
    },
    fail: async () => {
      state = "pending";
    }
  });

  assert.equal(await drainOutbox(createProcessor(true), 1), 1);
  assert.equal(state, "pending");
  assert.equal(await drainOutbox(createProcessor(false), 1), 1);
  assert.equal(state, "delivered");
  assert.equal(sends, 2);
});

test("does not confirm a delivery when Evolution rejects it", async () => {
  let sendCount = 0;
  let confirmed = false;
  let failure: string | undefined;
  const delivery: ClaimedOutbox = {
    id: "outbox-2",
    destination_instance: "main",
    destination_number: "15551234567",
    payload_text: "Respuesta",
    lease_token: "lease-2"
  };
  await drainOutbox({
    claim: async () => delivery,
    authorize: async () => true,
    send: async () => {
      sendCount++;
      return { ok: false, error: "Evolution returned HTTP 503." };
    },
    confirm: async () => {
      confirmed = true;
    },
    fail: async (_item, error) => {
      failure = error;
    }
  }, 1);
  assert.equal(sendCount, 1);
  assert.equal(confirmed, false);
  assert.equal(failure, "Evolution returned HTTP 503.");
});

test("confirms a delivery after processor.send succeeds", async () => {
  const delivery: ClaimedOutbox = {
    id: "outbox-success",
    destination_instance: "main",
    destination_number: "15551234567",
    payload_text: "Reply",
    lease_token: "lease-success"
  };
  let sent: ClaimedOutbox | undefined;
  let confirmed: ClaimedOutbox | undefined;
  let failed = false;
  const steps: string[] = [];
  const count = await drainOutbox({
    claim: async () => delivery,
    authorize: async () => {
      steps.push("authorize");
      return true;
    },
    send: async (item) => {
      steps.push("send");
      sent = item;
      return { ok: true };
    },
    confirm: async (item) => {
      confirmed = item;
    },
    fail: async () => {
      failed = true;
    }
  }, 1);

  assert.equal(count, 1);
  assert.equal(sent, delivery);
  assert.equal(confirmed, delivery);
  assert.equal(failed, false);
  assert.deepEqual(steps, ["authorize", "send"]);
});

test("concurrent duplicate outbox wakes do not send the same active lease twice", async () => {
  const delivery: ClaimedOutbox = {
    id: "outbox-duplicate-wake",
    destination_instance: "main",
    destination_number: "15551234567",
    payload_text: "Reply",
    lease_token: "lease-duplicate-wake"
  };
  let state: "pending" | "sending" | "delivered" = "pending";
  let sends = 0;
  const processor = {
    claim: async () => {
      if (state !== "pending") return null;
      state = "sending";
      return delivery;
    },
    authorize: async () => true,
    send: async () => {
      sends++;
      return { ok: true };
    },
    confirm: async () => {
      state = "delivered";
    },
    fail: async () => undefined
  };

  const processed = await Promise.all([
    drainOutbox(processor, 1),
    drainOutbox(processor, 1)
  ]);

  assert.equal(sends, 1);
  assert.equal(state, "delivered");
  assert.equal(processed.reduce((total, count) => total + count, 0), 1);
});

test("does not call Evolution when begin dispatch rejects after human takeover", async () => {
  const delivery: ClaimedOutbox = {
    id: "outbox-takeover",
    destination_instance: "main",
    destination_number: "15551234567",
    payload_text: "Reply",
    lease_token: "lease-takeover"
  };
  const steps: string[] = [];
  let failed = false;
  const count = await drainOutbox({
    claim: async () => {
      steps.push("claim");
      return delivery;
    },
    authorize: async () => {
      steps.push("authorize");
      return false;
    },
    send: async () => {
      steps.push("send");
      return { ok: true };
    },
    confirm: async () => undefined,
    fail: async () => {
      failed = true;
    }
  }, 1);

  assert.equal(count, 1);
  assert.deepEqual(steps, ["claim", "authorize"]);
  assert.equal(failed, false);
});

test("does not call Evolution if begin dispatch cannot be confirmed", async () => {
  let sent = false;
  await assert.rejects(() => drainOutbox({
    claim: async () => ({
      id: "outbox-auth-error",
      destination_instance: "main",
      destination_number: "15551234567",
      payload_text: "Reply",
      lease_token: "lease-auth-error"
    }),
    authorize: async () => {
      throw new Error("backend unavailable");
    },
    send: async () => {
      sent = true;
      return { ok: true };
    },
    confirm: async () => undefined,
    fail: async () => undefined
  }, 1));
  assert.equal(sent, false);
});

test("records a thrown send error through processor.fail", async () => {
  const delivery: ClaimedOutbox = {
    id: "outbox-throw",
    destination_instance: "main",
    destination_number: "15551234567",
    payload_text: "Reply",
    lease_token: "lease-throw"
  };
  let failure: { item: ClaimedOutbox; error: string } | undefined;
  let confirmed = false;
  const count = await drainOutbox({
    claim: async () => delivery,
    authorize: async () => true,
    send: async () => {
      throw new Error("transport details");
    },
    confirm: async () => {
      confirmed = true;
    },
    fail: async (item, error) => {
      failure = { item, error };
    }
  }, 1);

  assert.equal(count, 1);
  assert.deepEqual(failure, { item: delivery, error: "Evolution connection failed." });
  assert.equal(confirmed, false);
});

test("leaves a claimed delivery for lease recovery if confirmation fails", async () => {
  let state = "sending";
  await assert.rejects(() => drainOutbox({
    claim: async () => ({
      id: "outbox-3",
      destination_instance: "main",
      destination_number: "15551234567",
      payload_text: "Respuesta",
      lease_token: "lease-3"
    }),
    authorize: async () => true,
    send: async () => ({ ok: true }),
    confirm: async () => {
      throw new Error("backend unavailable");
    },
    fail: async () => {
      state = "pending";
    }
  }, 1));
  assert.equal(state, "sending");
});

test("stops scheduling after the durable attempt limit is exhausted", async () => {
  let state: "pending" | "sending" | "failed" = "pending";
  let attempts = 0;
  const processor = {
    claim: async () => {
      if (state !== "pending") return null;
      state = "sending";
      attempts++;
      return {
        id: "outbox-4",
        destination_instance: "main",
        destination_number: "15551234567",
        payload_text: "Reply",
        lease_token: `lease-${attempts}`
      };
    },
    authorize: async () => true,
    send: async () => ({ ok: false, error: "Evolution returned HTTP 503." }),
    confirm: async () => undefined,
    fail: async () => {
      state = attempts >= 5 ? "failed" : "pending";
    }
  };
  for (let attempt = 0; attempt < 5; attempt++) await drainOutbox(processor, 1);
  assert.equal(attempts, 5);
  assert.equal(state, "failed");
  assert.equal(await drainOutbox(processor, 1), 0);
});

test("V4, Java outbox SQL, and worker types agree on destination_instance", () => {
  const migration = readFileSync(resolve(
    process.cwd(),
    "..",
    "core-java",
    "src",
    "main",
    "resources",
    "db",
    "migration",
    "V4__whatsapp_integration.sql"
  ), "utf8");
  const controller = readFileSync(resolve(
    process.cwd(),
    "..",
    "core-java",
    "src",
    "main",
    "java",
    "com",
    "omnisupport",
    "core",
    "PlatformController.java"
  ), "utf8");
  const outboxTypes = readFileSync(resolve(process.cwd(), "src", "outbox.ts"), "utf8");

  assert.match(migration, /destination_instance\s+TEXT\s+NOT NULL/);
  assert.match(controller, /destination_instance,\s*destination_number,\s*payload_text/);
  assert.match(controller, /RETURNING o\.id,\s*o\.destination_instance/);
  assert.match(outboxTypes, /destination_instance:\s*string/);
});

