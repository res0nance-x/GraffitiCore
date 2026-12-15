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
		'Usage: node folder-sender.mjs (--dir <graffiti-dir> | --url <url> --token <token>) ' +
		'--watch <folder> [--from <idKey>] [--to <peerOrIdKey> | --create-test-id] [--send-existing] [--poll-ms 500]'
	);
}

async function main() {
	const args = parseArgs(process.argv.slice(2));
	if (args.help || !args.watch) {
		usage();
		process.exit(args.help ? 0 : 1);
	}

	const watchDir = path.resolve(String(args.watch));
	fs.mkdirSync(watchDir, { recursive: true });

	const pollMs = Math.max(100, Number(args['poll-ms'] || 500));
	const sendExisting = Boolean(args['send-existing']);

	const client = new GraffitiClient({
		dir: args.dir ? path.resolve(String(args.dir)) : null,
		url: args.url ? String(args.url) : null,
		token: args.token ? String(args.token) : null,
	});

	let toKey = args.to ? String(args.to) : null;
	if (!toKey) {
		if (!args['create-test-id']) {
			console.error('Error: specify --to <peerOrIdKey> or pass --create-test-id');
			process.exit(1);
		}
		const created = await client.createIdentity({ persistent: true });
		toKey = created.peerKey || created.key;
		console.log(`[sender] Created test identity: name=${created.name} key=${created.key} peerKey=${created.peerKey}`);
	}

	let fromKey = args.from ? String(args.from) : null;
	if (!fromKey) {
		const identities = await client.listIdentities();
		if (identities.length === 0) {
			const created = await client.createIdentity({ persistent: true });
			fromKey = created.key;
			console.log(`[sender] Created sender identity: name=${created.name} key=${created.key}`);
		} else {
			const match = identities.find((id) => id.key === toKey || id.peerKey === toKey);
			fromKey = (match || identities[0]).key;
		}
	}

	console.log(`[sender] Watching folder: ${watchDir}`);
	console.log(`[sender] From identity:   ${fromKey}`);
	console.log(`[sender] To recipient:    ${toKey}`);

	const knownFiles = new Map();
	if (!sendExisting) {
		for (const entry of fs.readdirSync(watchDir, { withFileTypes: true })) {
			if (!entry.isFile() || entry.name.startsWith('.')) continue;
			const fullPath = path.join(watchDir, entry.name);
			const st = fs.statSync(fullPath);
			knownFiles.set(entry.name, `${st.size}:${st.mtimeMs}`);
		}
		if (knownFiles.size > 0) {
			console.log(`[sender] Skipping ${knownFiles.size} pre-existing file(s) (pass --send-existing to send them)`);
		}
	}

	const pendingStability = new Map();
	let scanning = false;

	async function scanOnce() {
		if (scanning) return;
		scanning = true;
		try {
			const entries = fs.readdirSync(watchDir, { withFileTypes: true });
			const presentNames = new Set();

			for (const entry of entries) {
				if (!entry.isFile() || entry.name.startsWith('.')) continue;
				presentNames.add(entry.name);

				const fullPath = path.join(watchDir, entry.name);
				let st;
				try {
					st = fs.statSync(fullPath);
				} catch {
					continue;
				}
				const sig = `${st.size}:${st.mtimeMs}`;
				if (knownFiles.get(entry.name) === sig) {
					continue;
				}

				const prev = pendingStability.get(entry.name);
				if (!prev || prev.sig !== sig) {
					pendingStability.set(entry.name, { sig, stableCount: 1 });
					continue;
				}
				if (prev.stableCount < 1) {
					prev.stableCount++;
					continue;
				}

				pendingStability.delete(entry.name);
				const data = fs.readFileSync(fullPath);
				const res = await client.sendFile({
					identityKey: fromKey,
					peerKey: toKey,
					fileName: entry.name,
					data,
				});
				knownFiles.set(entry.name, sig);
				console.log(
					`[sender] Sent "${entry.name}" (${data.length} bytes) -> recipient=${toKey} messageKey=${res.key}`
				);
			}

			for (const name of [...pendingStability.keys()]) {
				if (!presentNames.has(name)) pendingStability.delete(name);
			}
			for (const name of [...knownFiles.keys()]) {
				if (!presentNames.has(name)) knownFiles.delete(name);
			}
		} catch (err) {
			console.error(`[sender] Error: ${err.message}`);
		} finally {
			scanning = false;
		}
	}

	await scanOnce();
	const timer = setInterval(scanOnce, pollMs);

	const shutdown = () => {
		clearInterval(timer);
		console.log('[sender] Stopped.');
		process.exit(0);
	};
	process.on('SIGINT', shutdown);
	process.on('SIGTERM', shutdown);
}

main().catch((err) => {
	console.error(`[sender] Fatal: ${err.message}`);
	process.exit(1);
});
