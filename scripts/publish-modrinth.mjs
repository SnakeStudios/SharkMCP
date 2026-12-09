#!/usr/bin/env node
/**
 * Publish the built SharkMCP jars to Modrinth, one version per Minecraft target.
 *
 * Usage:
 *   node scripts/publish-modrinth.mjs [--dry-run] [--force]
 *       [--dir <path>] [--mod-version <version>] [--project <id>] [--token-file <path>]
 *
 * The token is read from, in order:
 *   1. the MODRINTH_TOKEN environment variable
 *   2. the --token-file argument
 *   3. .modrinth-token in the working directory
 *   4. ~/.config/sharkmcp/modrinth-token
 *   5. ~/.modrinth-token
 */

import { existsSync } from "node:fs";
import { readFile, readdir } from "node:fs/promises";
import { homedir } from "node:os";
import { basename, join, resolve } from "node:path";

const API = "https://api.modrinth.com/v2";
const DEFAULT_PROJECT = "53nq5IOG";
const FABRIC_API_PROJECT = "P7dR8mSH";
const REPO = "https://github.com/SnakeStudios/SharkMCP";
const USER_AGENT = "SharkMCP-publisher/1.0 (Snake Studios; https://github.com/SnakeStudios/SharkMCP)";
const PROJECT_TITLE = "SharkMCP";
const PROJECT_DESCRIPTION = "A Fabric client mod that gives an AI eyes and hands in Minecraft through a localhost-only MCP server.";

function option(name) {
	const index = process.argv.indexOf(name);
	return index >= 0 ? process.argv[index + 1] : undefined;
}

const dryRun = process.argv.includes("--dry-run");
const force = process.argv.includes("--force");
const syncProject = process.argv.includes("--sync-project");
const projectId = option("--project") ?? DEFAULT_PROJECT;

function escapeRegExp(value) {
	return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function compareVersions(a, b) {
	const left = a.split(/[.-]/).map(Number);
	const right = b.split(/[.-]/).map(Number);
	for (let i = 0; i < Math.max(left.length, right.length); i++) {
		const delta = (left[i] ?? 0) - (right[i] ?? 0);
		if (delta !== 0) return delta;
	}
	return a.localeCompare(b);
}

function readValue(text) {
	const line = text.split(/\r?\n/).find((value) => value.trim() && !value.trim().startsWith("#"));
	if (!line) return "";
	const value = line.includes("=") ? line.slice(line.indexOf("=") + 1) : line;
	return value.trim().replace(/^"(.*)"$/, "$1").replace(/^'(.*)'$/, "$1");
}

async function readToken() {
	const fromEnvironment = process.env.MODRINTH_TOKEN?.trim();
	if (fromEnvironment) return fromEnvironment;

	const explicit = option("--token-file");
	const candidates = [
		explicit ? resolve(explicit) : null,
		resolve(".modrinth-token"),
		join(homedir(), ".config", "sharkmcp", "modrinth-token"),
		join(homedir(), ".modrinth-token"),
	].filter(Boolean);

	for (const file of candidates) {
		if (!existsSync(file)) continue;
		const token = readValue(await readFile(file, "utf8"));
		if (token) return token;
	}

	throw new Error("No Modrinth token. Set MODRINTH_TOKEN, pass --token-file, or write ~/.config/sharkmcp/modrinth-token.");
}

async function readModVersion() {
	const fromArgument = option("--mod-version");
	if (fromArgument) return fromArgument;
	const properties = await readFile(resolve("stonecutter.properties.toml"), "utf8");
	const match = properties.match(/^\s*mod\.version\s*=\s*"([^"]+)"/m);
	if (!match) throw new Error("Could not find mod.version in stonecutter.properties.toml");
	return match[1];
}

async function api(path, token, init = {}) {
	const response = await fetch(`${API}${path}`, {
		...init,
		headers: {
			Authorization: token,
			"User-Agent": USER_AGENT,
			...(init.headers ?? {}),
		},
	});
	const text = await response.text();
	let body = null;
	if (text) {
		try {
			body = JSON.parse(text);
		} catch {
			body = text;
		}
	}
	return { response, body, text };
}

function payload(project, modVersion, minecraftVersion) {
	const sha = process.env.GITHUB_SHA?.slice(0, 7);
	const versionNumber = `${modVersion}+${minecraftVersion}`;
	return {
		name: `SharkMCP ${modVersion} for Minecraft ${minecraftVersion} (Fabric)`,
		version_number: versionNumber,
		changelog: process.env.MODRINTH_CHANGELOG?.trim() || [
			`Built from ${sha ? `\`${sha}\`` : "the main branch"}.`,
			"",
			`See the [release notes](${REPO}/releases/tag/v${modVersion}) and the [commit history](${REPO}/commits/main).`,
		].join("\n"),
		dependencies: [{ project_id: FABRIC_API_PROJECT, dependency_type: "required" }],
		game_versions: [minecraftVersion],
		version_type: "release",
		loaders: ["fabric"],
		featured: false,
		environment: "client_only",
		project_id: project,
		file_parts: ["file"],
		primary_file: "file",
	};
}

async function syncProjectPage(token) {
	const source = existsSync(resolve("MODRINTH.md")) ? "MODRINTH.md" : "README.md";
	const text = await readFile(resolve(source), "utf8");
	const body = text
		.replaceAll('src="modrinth.png"', `src="${REPO}/raw/main/modrinth.png"`)
		.replaceAll("](LICENSE)", `](${REPO}/blob/main/LICENSE)`);

	if (dryRun) {
		console.log(`would sync the Modrinth project page from ${source}`);
		return;
	}

	const result = await api(`/project/${encodeURIComponent(projectId)}`, token, {
		method: "PATCH",
		headers: { "Content-Type": "application/json" },
		body: JSON.stringify({
			title: PROJECT_TITLE,
			description: PROJECT_DESCRIPTION,
			body,
			categories: ["utility"],
			additional_categories: [],
			client_side: "required",
			server_side: "unsupported",
		}),
	});
	if (!result.response.ok) {
		throw new Error(`Could not update the Modrinth project: HTTP ${result.response.status} ${result.text}`);
	}
	console.log(`synced the Modrinth project page from ${source}`);
}

async function main() {
	const token = await readToken();
	if (syncProject) await syncProjectPage(token);
	const modVersion = await readModVersion();
	const directory = resolve(option("--dir") ?? join("build", "libs", modVersion));
	const namePattern = new RegExp(`^sharkmcp-${escapeRegExp(modVersion)}\\+(.+)\\.jar$`);

	const jars = (await readdir(directory))
		.map((name) => {
			const match = name.match(namePattern);
			return match ? { name, minecraftVersion: match[1] } : null;
		})
		.filter(Boolean)
		.sort((left, right) => compareVersions(left.minecraftVersion, right.minecraftVersion));

	if (jars.length === 0) {
		throw new Error(`No sharkmcp-${modVersion}+<minecraft>.jar files found in ${directory}`);
	}

	const listed = await api(`/project/${encodeURIComponent(projectId)}/version`, token);
	if (!listed.response.ok) {
		throw new Error(`Could not list Modrinth versions: HTTP ${listed.response.status} ${listed.text}`);
	}
	const existing = new Set((listed.body ?? []).map((version) => version.version_number));

	let failed = false;
	for (const jar of jars) {
		const versionNumber = `${modVersion}+${jar.minecraftVersion}`;
		if (existing.has(versionNumber) && !force) {
			console.log(`skip ${versionNumber} (already on Modrinth)`);
			continue;
		}

		const data = payload(projectId, modVersion, jar.minecraftVersion);
		if (dryRun) {
			console.log(`would upload ${jar.name} as ${versionNumber} for Minecraft ${jar.minecraftVersion}`);
			continue;
		}

		try {
			const form = new FormData();
			form.append("data", JSON.stringify(data));
			form.append("file", new Blob([await readFile(join(directory, jar.name))], { type: "application/java-archive" }), basename(jar.name));

			const response = await fetch(`${API}/version`, {
				method: "POST",
				headers: { Authorization: token, "User-Agent": USER_AGENT },
				body: form,
			});
			const text = await response.text();

			if (!response.ok) {
				if (response.status === 400 && /already exists|duplicate/i.test(text)) {
					console.log(`skip ${versionNumber} (already exists)`);
					continue;
				}
				console.error(`failed ${versionNumber}: HTTP ${response.status} ${text}`);
				failed = true;
				continue;
			}

			const created = JSON.parse(text);
			console.log(`uploaded ${versionNumber} -> https://modrinth.com/mod/sharkmcp/version/${created.id}`);
		} catch (error) {
			console.error(`failed ${versionNumber}: ${error.message}`);
			failed = true;
		}
	}

	if (failed) process.exitCode = 1;
}

main().catch((error) => {
	console.error(error.message);
	process.exitCode = 1;
});
