const RETURN_PAGES = ['/admin', '/admin/tasks', '/admin/upload', '/admin/mirror'];
const ROUTE_PREFIX = '/admin#/';
const ANSWER_PARAMS = ['code', 'state', 'error', 'error_description', 'iss'];

function base64Url(bytes) {
    return btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function randomToken(source = crypto) {
    return base64Url(source.getRandomValues(new Uint8Array(32)));
}

export async function challengeOf(verifier, subtle = crypto.subtle) {
    const digest = await subtle.digest('SHA-256', new TextEncoder().encode(verifier));
    return base64Url(new Uint8Array(digest));
}

export function parseAnswer(search) {
    const params = new URLSearchParams(search);
    const code = params.get('code');
    const error = params.get('error');
    if (!code && !error) return null;
    return { code, error, description: params.get('error_description'), state: params.get('state') };
}

export function withoutAnswer(search) {
    const params = new URLSearchParams(search);
    ANSWER_PARAMS.forEach(name => params.delete(name));
    const rest = params.toString();
    return rest ? `?${rest}` : '';
}

export function returnPage(value) {
    if (typeof value !== 'string') return null;
    return RETURN_PAGES.includes(value) || value.startsWith(ROUTE_PREFIX) ? value : null;
}

export function basePath(pathname) {
    return pathname.replace(/\/admin(\/[^/]*)?\/?$/, '');
}

export function currentPage(pathname, hash) {
    const path = pathname.slice(basePath(pathname).length).replace(/\/$/, '');
    return returnPage(`${path}${hash.startsWith('#/') ? hash : ''}`) ?? '/admin';
}

export function navigationTo(current, target) {
    if (current === target) return 'stay';
    const [document, fragment] = target.split('#');
    return fragment !== undefined && current.split('#')[0] === document ? 'fragment' : 'load';
}

export function isWebAddress(value) {
    try {
        return ['http:', 'https:'].includes(new URL(value).protocol);
    } catch (e) {
        return false;
    }
}

export function screenFor(options) {
    const label = options?.oidc?.label;
    const sso = label ? { label } : null;
    const mode = sso ? options.passwordLogin : 'EVERYONE';
    return { sso, password: mode !== 'OFF', ssoFirst: mode === 'ADMINS' || mode === 'OFF' };
}
