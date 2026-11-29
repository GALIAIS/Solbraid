import fs from "node:fs/promises";
import path from "node:path";
import {createHash, randomUUID} from "node:crypto";

// Keep image bytes out of the repeatedly rewritten session JSON and history frames.
// Content-addressed files also remain valid when a session is forked or rewound.
export async function persistSessionImages(root, images) {
  if (images.length > 4) throw new Error("最多发送 4 张图片");
  const decoded = images.map(image => {
    if (typeof image?.base64 !== "string" || image.base64.length > 12 * 1024 * 1024 ||
        !/^image\/(jpeg|png|webp|gif|bmp)$/i.test(image.mimeType || "image/jpeg")) throw new Error("图片格式无效");
    const encoded = image.base64.replace(/\s/g, "");
    if (!encoded || !/^[A-Za-z0-9+/]*={0,2}$/.test(encoded)) throw new Error("图片数据无效");
    const data = Buffer.from(encoded, "base64");
    if (!data.length || data.toString("base64").replace(/=+$/, "") !== encoded.replace(/=+$/, "")) throw new Error("图片数据无效");
    return {data, mimeType: image.mimeType || "image/jpeg", name: image.name || "图片"};
  });
  if (decoded.reduce((n, image) => n + image.data.length, 0) > 7 * 1024 * 1024) throw new Error("图片总大小超过上限");
  const result = [];
  for (const {data, mimeType, name} of decoded) {
    const hash = createHash("sha256").update(data).digest("hex");
    const file = path.join(root, ".images", hash);
    await fs.mkdir(path.dirname(file), {recursive: true, mode: 0o700});
    const temporary = `${file}.${randomUUID()}.part`;
    try {
      await fs.writeFile(temporary, data, {mode: 0o600});
      await fs.rename(temporary, file);
    } finally { await fs.rm(temporary, {force: true}); }
    result.push({type: "localImage", path: file, mimeType, name});
  }
  return result;
}

// Print-mode agy accepts only text. References survive its native history and are
// resolved into real Gemini image parts at our authenticated local gateway.
export function promptWithSessionImages(text, images) {
  if (!images.length) return text;
  return text + "\n" + images.map(image => {
    const hash = path.basename(image.path);
    if (!/^[a-f0-9]{64}$/.test(hash) || !/^image\/(jpeg|png|webp|gif|bmp)$/i.test(image.mimeType)) throw new Error("图片引用无效");
    return `[[solbraid-image:${hash}:${image.mimeType}]]`;
  }).join("\n");
}

export async function expandSessionImageReferences(body, root) {
  if (!Array.isArray(body?.contents)) return body;
  const contents = [];
  for (const content of body.contents) {
    if (content?.role !== "user" || !Array.isArray(content.parts)) { contents.push(content); continue; }
    const parts = [];
    let imageCount = 0;
    for (const part of content.parts) {
      if (typeof part?.text !== "string") { parts.push(part); continue; }
      const matches = [...part.text.matchAll(/\[\[solbraid-image:([a-f0-9]{64}):(image\/(?:jpeg|png|webp|gif|bmp))\]\]/gi)];
      if (!matches.length) { parts.push(part); continue; }
      let start = 0;
      for (const match of matches) {
        if (++imageCount > 4) throw new Error("消息图片数量超过上限");
        if (match.index > start) parts.push({text: part.text.slice(start, match.index)});
        const file = path.join(root, ".images", match[1]);
        const stat = await fs.stat(file);
        if (!stat.isFile() || stat.size > 8 * 1024 * 1024) throw new Error("会话图片不可用");
        const data = await fs.readFile(file);
        parts.push({inlineData: {mimeType: match[2], data: data.toString("base64")}});
        start = match.index + match[0].length;
      }
      if (start < part.text.length) parts.push({text: part.text.slice(start)});
    }
    contents.push({...content, parts});
  }
  return {...body, contents};
}
