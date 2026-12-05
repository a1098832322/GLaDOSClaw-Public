const { contextBridge, ipcRenderer } = require('electron');

const invoke = (channel, ...args) => ipcRenderer.invoke(channel, ...args);
const subscribe = (channel, callback) => {
    const listener = (_event, payload) => callback(payload);
    ipcRenderer.on(channel, listener);
    return () => ipcRenderer.removeListener(channel, listener);
};

contextBridge.exposeInMainWorld('pet', {
    role: new URLSearchParams(location.search).get('role') || 'pet',
    state: () => invoke('pet:role', 'state'),
    openChat: () => invoke('pet:role', 'open-chat'),
    openApproval: () => invoke('pet:role', 'open-approval'),
    submit: (payload) => invoke('pet:role', 'submit', payload),
    cancel: (payload) => invoke('pet:role', 'cancel', payload),
    dragStart: () => invoke('pet:role', 'drag-start'),
    dragMove: () => invoke('pet:role', 'drag-move'),
    dragEnd: () => invoke('pet:role', 'drag-end'),
    hide: () => invoke('pet:role', 'hide'),
    openMain: () => invoke('pet:role', 'open-main'),
    play: (actionKey) => invoke('pet:role', 'play', { actionKey }),
    onState: (cb) => subscribe('pet:state', cb),
    onReply: (cb) => subscribe('pet:reply', cb),
    onPlay: (cb) => subscribe('pet:play', cb),
});
