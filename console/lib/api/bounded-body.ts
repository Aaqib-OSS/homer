/**
 * Reads at most `cap` bytes of `response`'s body as UTF-8 and cancels the rest. A
 * trailing partial character is dropped, never decoded into a replacement glyph.
 */
export async function readCappedBody(
  response: Response,
  cap: number,
): Promise<{ content: string; truncated: boolean }> {
  const reader = response.body?.getReader();
  if (!reader) return { content: '', truncated: false };
  const decoder = new TextDecoder();
  let content = '';
  let bytes = 0;
  for (let chunk = await reader.read(); !chunk.done; chunk = await reader.read()) {
    const take = Math.min(chunk.value.byteLength, cap - bytes);
    bytes += take;
    content += decoder.decode(chunk.value.subarray(0, take), { stream: true });
    if (take < chunk.value.byteLength) {
      await reader.cancel();
      return { content, truncated: true };
    }
  }
  return { content: content + decoder.decode(), truncated: false };
}
