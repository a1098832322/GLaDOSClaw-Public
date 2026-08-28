// Regression: a restored background-generation banner must follow its AI reply.
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');

const chatSourcePath = path.join(__dirname, '..', '..', 'main', 'resources', 'web', 'js', 'app-chat.js');
const chatSource = fs.readFileSync(chatSourcePath, 'utf8');
const renderPreviewSource = chatSource.slice(
    chatSource.indexOf('GLaDOSConsole.prototype.renderStreamingResponsePreview'),
    chatSource.indexOf('GLaDOSConsole.prototype.removeStreamingResponsePreview')
);
assert(renderPreviewSource.includes('this.placeRunningTaskBanner(messagesDiv);'),
    'streaming preview rendering must reposition the running-task banner');

class Element {
    constructor(id = '', className = '') {
        this.id = id;
        this.className = className;
        this.parentElement = null;
        this.children = [];
    }

    get nextSibling() {
        if (!this.parentElement) return null;
        const index = this.parentElement.children.indexOf(this);
        return this.parentElement.children[index + 1] || null;
    }

    appendChild(child) {
        if (child.parentElement) child.parentElement.removeChild(child);
        child.parentElement = this;
        this.children.push(child);
        return child;
    }

    insertBefore(child, reference) {
        if (child.parentElement) child.parentElement.removeChild(child);
        child.parentElement = this;
        const index = reference ? this.children.indexOf(reference) : -1;
        if (index < 0) this.children.push(child);
        else this.children.splice(index, 0, child);
        return child;
    }

    removeChild(child) {
        const index = this.children.indexOf(child);
        if (index >= 0) this.children.splice(index, 1);
        child.parentElement = null;
    }

    querySelectorAll(selector) {
        if (selector !== '.message.assistant') return [];
        return this.children.filter((child) => child.className.includes('message')
            && child.className.includes('assistant'));
    }
}

const elements = new Map();
global.GLaDOSConsole = function GLaDOSConsole() {};
global.document = {
    getElementById: (id) => elements.get(id) || null,
    querySelector: () => null,
    createElement: () => new Element()
};

require(chatSourcePath);

const app = Object.create(GLaDOSConsole.prototype);
const messages = new Element('chatMessages');
const previousReply = new Element('', 'message assistant');
const banner = new Element('runningTaskBanner', 'running-task-banner');
const streamingReply = new Element('streamingResponsePreview', 'message assistant streaming-response-preview');
elements.set('chatMessages', messages);
elements.set('runningTaskBanner', banner);
elements.set('streamingResponsePreview', streamingReply);

// This is the previous broken order from a restored task: banner before reply.
messages.appendChild(previousReply);
messages.appendChild(banner);
messages.appendChild(streamingReply);
app.placeRunningTaskBanner(messages);
assert.deepStrictEqual(messages.children, [previousReply, streamingReply, banner],
    'the background-generation banner must be immediately below the streaming AI reply');

// Without a streaming preview, keep the banner below the latest completed AI bubble.
elements.delete('streamingResponsePreview');
messages.removeChild(streamingReply);
messages.insertBefore(banner, previousReply);
app.placeRunningTaskBanner(messages);
assert.deepStrictEqual(messages.children, [previousReply, banner],
    'the banner must follow the latest assistant bubble when no preview exists');

console.log('ALL PASS: running-task banner follows the AI response');
