import http from "node:http";
import fs from "node:fs/promises";
import path from "node:path";

const directory = path.resolve(process.argv[2] || ".agent-notes/device-acceptance/results");
await fs.mkdir(directory, {recursive: true});
const server = http.createServer(async (request, response) => {
  const name = request.url.slice(1);
  if (request.method !== "POST" || !/^[a-zA-Z0-9_-]+\.(png|json|txt)$/.test(name)) {
    response.writeHead(400).end();
    return;
  }
  try {
    const chunks = [];
    let size = 0;
    for await (const chunk of request) {
      size += chunk.length;
      if (size > 30 * 1024 * 1024) { response.writeHead(413).end(); return; }
      chunks.push(chunk);
    }
    await fs.writeFile(path.join(directory, name), Buffer.concat(chunks));
    console.log(`${name}: ${size} bytes`);
    response.writeHead(200).end("saved");
  } catch (error) {
    console.error(error.message);
    response.writeHead(500).end();
  }
});
server.listen(40461, "127.0.0.1", () => console.log(`Device evidence receiver: ${directory}`));
