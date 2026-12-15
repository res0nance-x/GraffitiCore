import fs from 'node:fs';
import path from 'node:path';

/**
 * Resolve Graffiti API connection info from explicit args, environment variables,
 * or `<dir>/api.json` written by Graffiti on startup.
 */
export function resolveConnection({ url, token, dir } = {}) {
	const envUrl = process.env.GRAFFITI_API_URL;
	const envToken = process.env.GRAFFITI_API_TOKEN;

	let baseUrl = url || envUrl || null;
	let authToken = token || envToken || null;

	if ((!baseUrl || !authToken) && dir) {
		const apiJsonPath = path.join(dir, 'api.json');
		if (!fs.existsSync(apiJsonPath)) {
			throw new Error(`Discovery file not found: ${apiJsonPath}`);
		}
		const info = JSON.parse(fs.readFileSync(apiJsonPath, 'utf8'));
		if (!baseUrl) baseUrl = info.url || (info.port ? `http://localhost:${info.port}` : null);
		if (!authToken) authToken = info.token || null;
	}

	if (!baseUrl) {
		throw new Error('Missing Graffiti API URL (pass --url, --dir, or set GRAFFITI_API_URL)');
	}
	if (!authToken) {
		throw new Error('Missing Graffiti API token (pass --token, --dir, or set GRAFFITI_API_TOKEN)');
	}

	return {
		url: baseUrl.replace(/\/+$/, ''),
		token: authToken,
	};
}

export class GraffitiClient {
	constructor({ url = null, token = null, dir = null } = {}) {
		this.explicitUrl = url;
		this.explicitToken = token;
		this.dir = dir;
		const resolved = resolveConnection({ url, token, dir });
		this.url = resolved.url;
		this.token = resolved.token;
	}

	refreshConnection() {
		const resolved = resolveConnection({
			url: this.explicitUrl,
			token: this.explicitToken,
			dir: this.dir,
		});
		this.url = resolved.url;
		this.token = resolved.token;
		return resolved;
	}

	async requestJson(endpoint, options = {}) {
		const { headers = {}, ...rest } = options;
		const res = await fetch(`${this.url}${endpoint}`, {
			...rest,
			headers: {
				Authorization: `Bearer ${this.token}`,
				...headers,
			},
		});
		const text = await res.text();
		let data;
		try {
			data = JSON.parse(text);
		} catch {
			throw new Error(`HTTP ${res.status} from ${endpoint}: ${text.slice(0, 200)}`);
		}
		if (!res.ok || data.ok === false) {
			throw new Error(data.error || `HTTP ${res.status} from ${endpoint}`);
		}
		return data;
	}

	async listIdentities() {
		const data = await this.requestJson('/api/identities');
		return data.identities || [];
	}

	async createIdentity({ persistent = true } = {}) {
		return this.requestJson('/api/identity/create', {
			method: 'POST',
			headers: { 'Content-Type': 'application/json' },
			body: JSON.stringify({ persistent }),
		});
	}

	async listPeers() {
		const data = await this.requestJson('/api/peers');
		return data.peers || [];
	}

	async listMessages({ recipient, author, since, hasContent, includeMeta, limit } = {}) {
		const qs = new URLSearchParams();
		if (recipient) qs.set('recipient', Array.isArray(recipient) ? recipient.join(',') : recipient);
		if (author) qs.set('author', Array.isArray(author) ? author.join(',') : author);
		if (since !== undefined && since !== null) qs.set('since', String(since));
		if (hasContent !== undefined) qs.set('hasContent', String(Boolean(hasContent)));
		if (includeMeta !== undefined) qs.set('includeMeta', String(Boolean(includeMeta)));
		if (limit !== undefined && limit !== null) qs.set('limit', String(limit));
		const query = qs.toString();
		const data = await this.requestJson(`/api/messages${query ? `?${query}` : ''}`);
		return data.messages || [];
	}

	async getMessageMeta(key) {
		const qs = new URLSearchParams({ key });
		const data = await this.requestJson(`/api/message/meta?${qs}`);
		return data.meta;
	}

	async downloadContent(key) {
		const qs = new URLSearchParams({ key });
		const res = await fetch(`${this.url}/api/content?${qs}`, {
			headers: { Authorization: `Bearer ${this.token}` },
		});
		if (!res.ok) {
			const msg = await res.text().catch(() => res.statusText);
			throw new Error(`HTTP ${res.status} downloading content ${key}: ${msg}`);
		}
		const contentType = res.headers.get('content-type') || 'application/octet-stream';
		const buffer = Buffer.from(await res.arrayBuffer());
		return { buffer, contentType };
	}

	async sendText({ identityKey, peerKey, text, async = false }) {
		const qs = new URLSearchParams({ identityKey, peerKey });
		if (async) qs.set('async', 'true');
		return this.requestJson(`/api/message/send/text?${qs}`, {
			method: 'POST',
			headers: { 'Content-Type': 'text/plain; charset=utf-8' },
			body: text,
		});
	}

	async sendFile({
		identityKey,
		peerKey,
		fileName,
		data,
		contentType = 'application/octet-stream',
		async = false,
	}) {
		const qs = new URLSearchParams({
			identityKey,
			peerKey,
			file: fileName,
		});
		if (async) qs.set('async', 'true');
		return this.requestJson(`/api/message/send/file?${qs}`, {
			method: 'POST',
			headers: { 'Content-Type': contentType },
			body: data,
		});
	}

	/**
	 * Subscribe to `/api/events` with automatic reconnect and exponential backoff.
	 */
	subscribeEvents({
		topics = ['*'],
		includeLocal = true,
		includeMetaOnly = false,
		onEvent,
		onOpen,
		onClose,
		onError,
		pingIntervalMs = 30_000,
	}) {
		let stopped = false;
		let ws = null;
		let reconnectTimer = null;
		let pingTimer = null;
		let backoffMs = 500;
		const topicList = Array.isArray(topics) ? topics : [topics];

		const clearTimers = () => {
			if (reconnectTimer) {
				clearTimeout(reconnectTimer);
				reconnectTimer = null;
			}
			if (pingTimer) {
				clearInterval(pingTimer);
				pingTimer = null;
			}
		};

		const scheduleReconnect = () => {
			if (stopped || reconnectTimer) return;
			const wait = backoffMs;
			backoffMs = Math.min(backoffMs * 2, 10_000);
			reconnectTimer = setTimeout(() => {
				reconnectTimer = null;
				connect();
			}, wait);
		};

		const connect = () => {
			if (stopped) return;
			try {
				this.refreshConnection();
			} catch (err) {
				if (onError) onError(err);
				scheduleReconnect();
				return;
			}

			const httpUrl = new URL(this.url);
			const wsProto = httpUrl.protocol === 'https:' ? 'wss:' : 'ws:';
			const wsUrl = new URL(`${wsProto}//${httpUrl.host}/api/events`);
			wsUrl.searchParams.set('topics', topicList.join(','));
			wsUrl.searchParams.set('includeLocal', String(Boolean(includeLocal)));
			wsUrl.searchParams.set('includeMetaOnly', String(Boolean(includeMetaOnly)));

			const socket = new WebSocket(wsUrl.toString(), {
				headers: { Authorization: `Bearer ${this.token}` },
			});
			ws = socket;

			socket.addEventListener('open', () => {
				backoffMs = 500;
				clearTimers();
				if (pingIntervalMs > 0) {
					pingTimer = setInterval(() => {
						if (socket.readyState === WebSocket.OPEN) {
							socket.send(JSON.stringify({ action: 'ping' }));
						}
					}, pingIntervalMs);
				}
				if (onOpen) onOpen(socket);
			});

			socket.addEventListener('message', (evt) => {
				try {
					const payload = JSON.parse(String(evt.data));
					if (onEvent) onEvent(payload);
				} catch (err) {
					if (onError) onError(err);
				}
			});

			socket.addEventListener('error', (evt) => {
				if (onError) onError(evt.error || new Error('WebSocket error'));
			});

			socket.addEventListener('close', (evt) => {
				clearTimers();
				if (onClose) onClose(evt);
				scheduleReconnect();
			});
		};

		connect();

		return {
			sendAction: (obj) => {
				if (ws && ws.readyState === WebSocket.OPEN) {
					ws.send(JSON.stringify(obj));
					return true;
				}
				return false;
			},
			close: () => {
				stopped = true;
				clearTimers();
				if (ws) {
					try {
						ws.close(1000, 'client shutdown');
					} catch {
						// ignore
					}
				}
			},
		};
	}
}
