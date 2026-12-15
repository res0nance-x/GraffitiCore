import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { GraffitiClient } from './graffiti-client.mjs';

function parseArgs(argv) {
	const args = {};
	for (let i = 0; i < argv.length; i++) {
		const key = argv[i];
		if (!key.startsWith('--')) continue;
		const name = key.slice(2);
		const next = argv[i + 1];
		if (!next || next.startsWith('--')) {
			args[name] = true;
		} else {
			args[name] = next;
			i++;
		}
	}
	return args;
}

function usage() {
	console.error(
		'Usage: node folder-receiver.mjs (--dir <graffiti-dir> | --url <url> --token <token>) ' +
		'--topic <idKey|*> --out <folder> [--catch-up] [--include-local true|false]'
	);
}

function sanitizeFileName(rawName, fallbackKey) {
	const base = path.basename(String(rawName || '')).replace(/[<>:"/\\|?*\x00-\x1F]/g, '_').trim();
	if (!base || base === '.' || base === '..') {
		return `${fallbackKey.slice(0, 12)}.bin`;
	}
	return base;
}

function uniqueOutputPath(outDir, fileName) {
	const parsed = path.parse(fileName);
	let candidate = path.join(outDir, fileName);
	let idx = 1;
	while (fs.existsSync(candidate)) {
		candidate = path.join(outDir, `${parsed.name}_${idx}${parsed.ext}`);
		idx++;
	}
	return candidate;
}

function isLikelyText(contentType, fileName, buffer) {
	if (contentType.startsWith('text/') || contentType.includes('json') || contentType.includes('xml')) {
		return true;
	}
	const ext = path.extname(fileName).toLowerCase();
	if (['.txt', '.md', '.json', '.csv', '.log', '.js', '.ts', '.mjs', '.kt', '.html', '.css'].includes(ext)) {
		return true;
	}
	for (let i = 0; i < Math.min(buffer.length, 512); i++) {
		if (buffer[i] === 0) return false;
	}
	return buffer.length > 0;
}

function loadCursor(cursorPath) {
	if (!fs.existsSync(cursorPath)) {
		return { lastFileTime: 0, processedKeys: [] };
	}
	try {
		const raw = JSON.parse(fs.readFileSync(cursorPath, 'utf8'));
		return {
			lastFileTime: Number(raw.lastFileTime || 0),
			processedKeys: Array.isArray(raw.processedKeys) ? raw.processedKeys : [],
		};
	} catch {
		return { lastFileTime: 0, processedKeys: [] };
	}
}

function saveCursor(cursorPath, lastFileTime, processedSet) {
	const recentKeys = [...processedSet].slice(-500);
	fs.writeFileSync(
		cursorPath,
		JSON.stringify({ lastFileTime, processedKeys: recentKeys }, null, 2) + '\n'
	);
}

async function main() {
	const args = parseArgs(process.argv.slice(2));
	if (args.help || !args.topic || !args.out) {
		usage();
		process.exit(args.help ? 0 : 1);
	}

	const topic = String(args.topic);
	const outDir = path.resolve(String(args.out));
	fs.mkdirSync(outDir, { recursive: true });

	const catchUp = Boolean(args['catch-up']);
	const includeLocal = args['include-local'] === undefined
		? true
		: String(args['include-local']).toLowerCase() !== 'false';

	const client = new GraffitiClient({
		dir: args.dir ? path.resolve(String(args.dir)) : null,
		url: args.url ? String(args.url) : null,
		token: args.token ? String(args.token) : null,
	});

	const cursorPath = path.join(outDir, '.graffiti-cursor.json');
	const cursor = loadCursor(cursorPath);
	let lastFileTime = cursor.lastFileTime;
	const processedKeys = new Set(cursor.processedKeys);
	let sessionFiles = 0;
	let sessionBytes = 0;
	let chain = Promise.resolve();

	async function processMessage(msg) {
		const key = msg.key;
		if (!key || processedKeys.has(key)) return;
		if (!msg.hasContent) {
			console.log(`[receiver] Metadata only for ${key}, requesting content download...`);
			return;
		}

		const meta = msg.name ? msg : { ...msg, ...(await client.getMessageMeta(key).catch(() => ({}))) };
		const { buffer, contentType } = await client.downloadContent(key);
		const safeName = sanitizeFileName(meta.name, key);
		const targetPath = uniqueOutputPath(outDir, safeName);
		fs.writeFileSync(targetPath, buffer);

		const sha256 = crypto.createHash('sha256').update(buffer).digest('hex');
		sessionFiles += 1;
		sessionBytes += buffer.length;

		if (typeof msg.fileTime === 'number' && msg.fileTime > lastFileTime) {
			lastFileTime = msg.fileTime;
		}
		processedKeys.add(key);
		saveCursor(cursorPath, lastFileTime, processedKeys);

		let textStats = '';
		if (isLikelyText(contentType, safeName, buffer)) {
			const text = buffer.toString('utf8');
			const lines = text.length === 0 ? 0 : text.split(/\r?\n/).length;
			const words = text.trim() ? text.trim().split(/\s+/).length : 0;
			textStats = ` lines=${lines} words=${words}`;
		}

		console.log(
			`[receiver] Saved "${path.basename(targetPath)}" | key=${key} author=${msg.author || msg.authorKey} ` +
			`topic=${msg.recipient || msg.recipientKey} type=${meta.type || contentType} ` +
			`bytes=${buffer.length} sha256=${sha256.slice(0, 16)}...${textStats}`
		);
		console.log(`[receiver] Session totals: files=${sessionFiles} bytes=${sessionBytes}`);
	}

	function enqueueMessage(msg) {
		chain = chain.then(() => processMessage(msg)).catch((err) => {
			console.error(`[receiver] Error processing ${msg?.key}: ${err.message}`);
		});
		return chain;
	}

	console.log(`[receiver] Output folder: ${outDir}`);
	console.log(`[receiver] Topic filter:  ${topic} (includeLocal=${includeLocal})`);

	if (catchUp) {
		const query = {
			hasContent: true,
			includeMeta: true,
		};
		if (topic !== '*') query.recipient = topic;
		if (lastFileTime > 0) query.since = lastFileTime;
		const missed = await client.listMessages(query);
		console.log(`[receiver] Catch-up found ${missed.length} message(s) (since=${lastFileTime})`);
		for (const m of missed) {
			await enqueueMessage(m);
		}
	}

	const subscription = client.subscribeEvents({
		topics: topic.split(',').map((t) => t.trim()).filter(Boolean),
		includeLocal,
		includeMetaOnly: false,
		onOpen: () => {
			console.log('[receiver] Connected to /api/events');
		},
		onEvent: (evt) => {
			if (evt.event === 'subscribed') {
				console.log(`[receiver] Subscribed to topics: ${JSON.stringify(evt.topics)}`);
			} else if (evt.event === 'message_received') {
				enqueueMessage(evt);
			} else if (evt.event === 'error') {
				console.error(`[receiver] Server error: ${evt.error}`);
			}
		},
		onClose: () => {
			console.log('[receiver] Event stream disconnected; will reconnect...');
		},
		onError: (err) => {
			console.error(`[receiver] WebSocket error: ${err.message}`);
		},
	});

	const shutdown = () => {
		subscription.close();
		console.log('[receiver] Stopped.');
		process.exit(0);
	};
	process.on('SIGINT', shutdown);
	process.on('SIGTERM', shutdown);
}

main().catch((err) => {
	console.error(`[receiver] Fatal: ${err.message}`);
	process.exit(1);
});
