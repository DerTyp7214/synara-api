import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(new URL('../../../main/resources/static/mirror.js', import.meta.url), 'utf8');
const MARKUP = '<img src=x onerror=alert(1)>';

class FakeElement {
    constructor(tag) {
        this.tag = tag;
        this.children = [];
        this.dataset = {};
        this.style = {};
        this.value = '';
        this.className = '';
        this.text = '';
        this.classList = { add() {}, remove() {}, toggle() {}, replace() {} };
    }

    get firstElementChild() {
        return this.children[0];
    }

    get textContent() {
        return this.text + this.children.map(child => child.textContent).join('');
    }

    set textContent(text) {
        this.children = [];
        this.text = String(text);
    }

    set innerHTML(html) {
        throw new Error(`innerHTML was set to ${html}`);
    }

    append(...children) {
        this.children.push(...children);
    }

    appendChild(child) {
        this.append(child);
    }

    replaceChildren(...children) {
        this.text = '';
        this.children = children;
    }

    descendants() {
        return this.children.flatMap(child => [child, ...child.descendants()]);
    }
}

async function openMirrorPage(answers = {}) {
    const elements = new Map();
    const elementById = id => {
        if (!elements.has(id)) elements.set(id, new FakeElement('div'));
        return elements.get(id);
    };
    elementById('target-user-options').append(new FakeElement('div'));
    const apiFetch = async url => ({ ok: true, status: 200, json: async () => answers[url] ?? [], text: async () => '' });
    const context = vm.createContext({
        document: {
            createElement: tag => new FakeElement(tag),
            getElementById: elementById,
            querySelector: () => new FakeElement('span'),
            querySelectorAll: () => [],
        },
        window: { location: { replace() {} } },
        console: { error: (...problem) => assert.fail(problem.join(' ')) },
        EventSource: class {
            close() {}
        },
        URLSearchParams,
        encodeURIComponent,
        testSession: { apiFetch, clearTokens() {} },
    });
    vm.runInContext(source.replace("import('/static/admin/session.js')", 'Promise.resolve(testSession)'), context);
    await new Promise(resolve => setImmediate(resolve));
    return { context, elementById };
}

const tagsOf = element => element.descendants().map(child => child.tag);

test('names of local users are shown as text', async () => {
    const { elementById } = await openMirrorPage({
        '/userInfo': { isAdmin: true },
        '/admin/mirror/local-users': [
            { id: 'a', username: 'alice', displayName: MARKUP },
            { id: 'b', username: MARKUP, profileImageId: '"><script>' },
        ],
    });
    const [, first, second] = elementById('target-user-options').children;
    assert.deepEqual(tagsOf(first), ['div', 'span']);
    assert.equal(first.children[1].textContent, MARKUP);
    assert.equal(first.dataset.value, 'a');
    assert.deepEqual(tagsOf(second), ['img', 'span']);
    assert.equal(second.children[0].src, '/image/byId/%22%3E%3Cscript%3E?size=64');
    assert.equal(second.children[1].textContent, MARKUP);
});

test('names of remote instances are shown as text', async () => {
    const { context, elementById } = await openMirrorPage({
        '/userInfo': { isAdmin: true },
        '/admin/mirror/remote-instances': [{ id: 's1', name: MARKUP }, { id: MARKUP }],
    });
    await context.fetchInstances();
    const options = elementById('proxy-instance-options').children;
    assert.deepEqual(options.map(option => option.children.at(-1).textContent), ['Select an instance...', `${MARKUP} (s1)`, MARKUP]);
    assert.deepEqual(options.map(tagsOf), [['span'], ['div', 'span'], ['div', 'span']]);
});

test('names of remote users and playlists are shown as text', async () => {
    const { context } = await openMirrorPage({ '/userInfo': { isAdmin: true } });
    const item = context.createCheckboxItem('"><b>', MARKUP, null, true);
    assert.deepEqual(tagsOf(item), ['input', 'span', 'div', 'span']);
    assert.equal(item.children[0].type, 'checkbox');
    assert.equal(item.children[0].value, '"><b>');
    assert.equal(item.children[3].textContent, MARKUP);

    const pictured = context.createCheckboxItem('p', 'Mix', '../x"', true);
    assert.deepEqual(tagsOf(pictured), ['input', 'span', 'img', 'span']);
    assert.match(pictured.children[2].src, /^\/admin\/mirror\/remote-image\/\.\.%2Fx%22\?/);
});

test('failed items and counts of the summary are shown as text', async () => {
    const { context, elementById } = await openMirrorPage({ '/userInfo': { isAdmin: true } });
    context.showSyncSummary({ songs: 3, existingSongs: 2, errors: 1, failedItems: [MARKUP] });
    const [songs, errors] = elementById('summary-grid').children;
    assert.deepEqual(songs.descendants().filter(child => child.children.length === 0).map(child => child.textContent), ['Songs', '3', '+2 existing']);
    assert.deepEqual(errors.descendants().filter(child => child.children.length === 0).map(child => child.textContent), ['Errors', '1']);
    const [row] = elementById('failed-items-list').children;
    assert.deepEqual(tagsOf(row), ['span', 'span']);
    assert.equal(row.children[1].textContent, MARKUP);
});

test('no markup is ever parsed', () => {
    assert.doesNotMatch(source, /innerHTML|outerHTML|insertAdjacentHTML|document\.write/);
});
