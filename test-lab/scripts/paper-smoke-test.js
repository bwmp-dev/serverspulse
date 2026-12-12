#!/usr/bin/env node

import fs from "node:fs";
import { createHash } from "node:crypto";
import os from "node:os";
import path from "node:path";
import {
  LoggedServer,
  parseArgs,
  ensureRequired,
  ensureFileExists,
  ensureDir,
  writeServersPulseConfig,
  writeEula,
  configureServerPort,
  randomServerPort,
  fetchJson,
  parseTimeout
} from "./smoke-common.js";

const usageText = [
  "Usage:",
  "  node test-lab/scripts/paper-smoke-test.js --minecraft-version <mc> --plugin-jar <path> [options]",
  "",
  "Options:",
  "  --paper-build <build>       Specific Paper build (default: latest for version)",
  "  --work-dir <path>           Reuse a working directory (default: temporary dir)",
  "  --boot-timeout <seconds>    Max seconds to wait for server startup (default: 600)",
  "  --command-timeout <seconds> Max seconds to wait for command output (default: 120)",
  ""
].join("\n");

const paperRequest = {
  headers: { "User-Agent": "ServersPulseTestLab/0.1.0 (https://github.com/bwmp-dev/serverspulse)" }
};

async function preparePaperJar(serverDir, mcVersion, requestedBuild) {
  const jarPath = (id) => path.join(serverDir, `paper-${mcVersion}-${id}.jar`);
  if (requestedBuild) {
    if (!/^\d+$/.test(requestedBuild)) throw new Error("Invalid Paper build number");
    if (fs.existsSync(jarPath(requestedBuild))) {
      return { paperJar: jarPath(requestedBuild), paperBuild: requestedBuild };
    }
  }

  const url = `https://fill.papermc.io/v3/projects/paper/versions/${encodeURIComponent(mcVersion)}/builds`;
  let build;
  if (requestedBuild) {
    build = await fetchJson(`${url}/${requestedBuild}`, paperRequest);
  } else {
    const builds = await fetchJson(url, paperRequest);
    build = builds.find((entry) => entry.channel === "STABLE") ?? builds[0];
  }
  const download = build?.downloads?.["server:default"];
  if (!Number.isInteger(build?.id) || !download?.url?.startsWith("https://fill-data.papermc.io/") || !download.checksums?.sha256) {
    throw new Error(`No Paper server download found for Minecraft ${mcVersion}`);
  }

  const paperJar = jarPath(build.id);
  const cached = fs.existsSync(paperJar);
  let bytes;
  if (cached) {
    bytes = fs.readFileSync(paperJar);
  } else {
    process.stdout.write(`Downloading Paper server: ${download.name}\n`);
    const response = await fetch(download.url, paperRequest);
    if (!response.ok) throw new Error(`Paper download failed (${response.status})`);
    bytes = Buffer.from(await response.arrayBuffer());
  }
  const hash = createHash("sha256").update(bytes).digest("hex");
  if (hash !== download.checksums.sha256) {
    throw new Error(`Paper server checksum mismatch for ${paperJar}`);
  }
  if (!cached) fs.writeFileSync(paperJar, bytes);
  return { paperJar, paperBuild: build.id };
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) {
    process.stdout.write(usageText);
    return;
  }

  ensureRequired(args, ["minecraft-version", "plugin-jar"], usageText);
  const minecraftVersion = args["minecraft-version"];
  const pluginJar = path.resolve(args["plugin-jar"]);
  ensureFileExists(pluginJar, "Plugin jar");

  const bootTimeout = parseTimeout(args["boot-timeout"], 600);
  const commandTimeout = parseTimeout(args["command-timeout"], 120);

  const hasWorkDir = Boolean(args["work-dir"]);
  const workDir = hasWorkDir
    ? path.resolve(args["work-dir"])
    : fs.mkdtempSync(path.join(os.tmpdir(), "serverspulse-paper-"));
  if (hasWorkDir) {
    ensureDir(workDir);
  }

  const serverDir = path.join(workDir, `server-paper-${minecraftVersion}`);
  const logPath = path.join(serverDir, "server.log");

  let server;
  try {
    ensureDir(serverDir);
    const { paperJar, paperBuild } = await preparePaperJar(serverDir, minecraftVersion, args["paper-build"]);

    process.stdout.write(`Preparing Paper smoke test for MC ${minecraftVersion} / build ${paperBuild}\n`);

    ensureDir(path.join(serverDir, "plugins", "serverspulse"));
    fs.copyFileSync(pluginJar, path.join(serverDir, "plugins", "serverspulse.jar"));
    writeServersPulseConfig(path.join(serverDir, "plugins", "serverspulse"));
    writeEula(serverDir);
    const serverPort = randomServerPort();
    configureServerPort(serverDir, serverPort);

    process.stdout.write(`Starting server on port ${serverPort}\n`);
    server = new LoggedServer({ serverDir, logPath });
    await server.start("java", ["-Djline.terminal=dumb", "-Dcom.mojang.eula.agree=true", "-jar", paperJar, "nogui"]);

    await server.waitForLogPattern("Done (", bootTimeout, "Timed out waiting for server startup.");

    process.stdout.write("Running command: serverspulse status\n");
    server.send("serverspulse status");
    await server.waitForLogPattern(
      "[ServersPulse] Agent:",
      commandTimeout,
      "Timed out waiting for /serverspulse status output."
    );

    process.stdout.write("Running command: serverspulse reload\n");
    server.send("serverspulse reload");
    await server.waitForLogPattern(
      "[ServersPulse] Configuration reloaded successfully.",
      commandTimeout,
      "Timed out waiting for /serverspulse reload output."
    );

    process.stdout.write("Command checks passed, stopping server\n");
    await server.stop();

    if (server.child && server.child.exitCode !== 0) {
      throw new Error(`Server exited with non-zero status (${server.child.exitCode}).\n${server.getTail()}`);
    }

    process.stdout.write(`Paper smoke test passed for MC ${minecraftVersion} / build ${paperBuild}\n`);
  } catch (error) {
    process.stderr.write(`${error.message}\n`);
    process.exitCode = 1;
  } finally {
    if (server) {
      await server.kill();
    }

    if (!hasWorkDir) {
      fs.rmSync(workDir, { recursive: true, force: true });
    }
  }
}

main();
