import { apiFetch, errorText, HttpError } from './session.js';

const MIN_DELAY = 1000;
const MAX_DELAY = 30000;
const RETRYABLE_CLIENT_ERRORS = new Set([408, 425, 429]);

export function createEventParser(onMessage) {
    let buffer = '';
    let scanned = 0;
    let skipLineFeed = false;
    let type = '';
    let data = [];

    const readLine = line => {
        if (line === '') {
            if (data.length) onMessage({ type: type || 'message', data: data.join('\n') });
            type = '';
            data = [];
            return;
        }
        const colon = line.indexOf(':');
        if (colon === 0) return;
        const field = colon < 0 ? line : line.slice(0, colon);
        const rest = colon < 0 ? '' : line.slice(colon + 1);
        const value = rest.startsWith(' ') ? rest.slice(1) : rest;
        if (field === 'data') data.push(value);
        else if (field === 'event') type = value;
    };

    return chunk => {
        if (!chunk) return;
        buffer += skipLineFeed && chunk[0] === '\n' ? chunk.slice(1) : chunk;
        skipLineFeed = false;
        const lineEnd = /\r\n|\r|\n/g;
        lineEnd.lastIndex = scanned;
        let start = 0;
        for (let match = lineEnd.exec(buffer); match; match = lineEnd.exec(buffer)) {
            const line = buffer.slice(start, match.index);
            start = lineEnd.lastIndex;
            skipLineFeed = match[0] === '\r' && start === buffer.length;
            readLine(line);
        }
        buffer = buffer.slice(start);
        scanned = buffer.length;
    };
}

export function openEventStream(url, { method = 'GET', headers = {}, body, onMessage, onStatus, onAuthLost }) {
    const init = {
        method,
        cache: 'no-store',
        headers: {
            Accept: 'text/event-stream',
            ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
            ...headers,
        },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    };
    let connection = null;
    let timer = null;
    let delay = MIN_DELAY;

    const disconnect = () => {
        clearTimeout(timer);
        const open = connection;
        connection = null;
        open?.abort();
    };

    const stop = () => {
        document.removeEventListener('visibilitychange', onVisibilityChange);
        disconnect();
    };

    const read = async (response, isCurrent) => {
        const reader = response.body.getReader();
        const decoder = new TextDecoder();
        let received = false;
        const parse = createEventParser(message => {
            if (!isCurrent()) return;
            if (!received) {
                received = true;
                delay = MIN_DELAY;
            }
            try {
                onMessage(message);
            } catch (e) {
                console.error(e);
            }
        });
        for (;;) {
            const { done, value } = await reader.read();
            if (done || !isCurrent()) return;
            parse(decoder.decode(value, { stream: true }));
        }
    };

    const connect = async () => {
        const own = new AbortController();
        const isCurrent = () => connection === own;
        connection = own;
        let openedAt = null;
        let error = null;
        let retryable = true;
        onStatus?.({ state: 'connecting', error: null });
        if (!isCurrent()) return;
        try {
            const response = await apiFetch(url, { ...init, signal: own.signal });
            if (!isCurrent()) return;
            if (response.status === 401) {
                stop();
                onAuthLost?.();
                return;
            }
            if (response.status !== 200) {
                retryable = response.status >= 500 || RETRYABLE_CLIENT_ERRORS.has(response.status);
                throw new HttpError(response.status, await errorText(response));
            }
            if (!response.headers.get('Content-Type')?.startsWith('text/event-stream')) {
                retryable = false;
                own.abort();
                throw new HttpError(response.status, 'The server did not answer with an event stream.');
            }
            openedAt = Date.now();
            onStatus?.({ state: 'open', error: null });
            await read(response, isCurrent);
        } catch (e) {
            error = e;
        }
        if (!isCurrent()) return;
        if (!retryable) {
            stop();
            onStatus?.({ state: 'failed', error });
            return;
        }
        connection = null;
        if (openedAt !== null && Date.now() - openedAt >= delay) delay = MIN_DELAY;
        timer = setTimeout(connect, delay);
        delay = Math.min(delay * 2, MAX_DELAY);
        onStatus?.({ state: 'waiting', error });
    };

    function onVisibilityChange() {
        disconnect();
        if (document.hidden) {
            onStatus?.({ state: 'paused', error: null });
            return;
        }
        delay = MIN_DELAY;
        connect();
    }

    document.addEventListener('visibilitychange', onVisibilityChange);
    if (document.hidden) onStatus?.({ state: 'paused', error: null });
    else connect();

    return stop;
}
