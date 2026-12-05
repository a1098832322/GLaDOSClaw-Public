const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('petBubble', {
    onText(callback) { ipcRenderer.on('pet:bubble', (_event, text) => callback(text)); },
    hover(hovered) { return ipcRenderer.invoke('pet:bubble-action', 'hover', Boolean(hovered)); },
    close() { return ipcRenderer.invoke('pet:bubble-action', 'close'); },
    openLink(url) { return ipcRenderer.invoke('pet:bubble-action', 'open-link', url); },
});
