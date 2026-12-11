export type ClaimedOutbox = {
  id: string;
  destination_instance: string;
  destination_number: string;
  payload_text: string;
  lease_token: string;
};

export type OutboxProcessor = {
  claim: (index: number) => Promise<ClaimedOutbox | null>;
  authorize: (delivery: ClaimedOutbox, index: number) => Promise<boolean>;
  send: (delivery: ClaimedOutbox, index: number) => Promise<{ ok: boolean; error?: string }>;
  confirm: (delivery: ClaimedOutbox, index: number) => Promise<void>;
  fail: (delivery: ClaimedOutbox, error: string, index: number) => Promise<void>;
};

export async function drainOutbox(processor: OutboxProcessor, limit = 20): Promise<number> {
  let processed = 0;
  for (let index = 0; index < limit; index++) {
    const delivery = await processor.claim(index);
    if (!delivery) break;
    processed++;
    if (!await processor.authorize(delivery, index)) continue;
    let result: { ok: boolean; error?: string };
    try {
      result = await processor.send(delivery, index);
    } catch {
      result = { ok: false, error: "Evolution connection failed." };
    }
    if (result.ok) {
      await processor.confirm(delivery, index);
    } else {
      await processor.fail(delivery, result.error ?? "Evolution delivery failed.", index);
    }
  }
  return processed;
}
