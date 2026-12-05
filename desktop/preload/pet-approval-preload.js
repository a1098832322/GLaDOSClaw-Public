const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('petApproval', {
    state: () => ipcRenderer.invoke('pet:approval', 'state'),
    resolve: (payload) => ipcRenderer.invoke('pet:approval', 'resolve', payload),
    diff: (id) => ipcRenderer.invoke('pet:approval', 'diff', { id }),
    onState: (callback) => ipcRenderer.on('pet:approval-state', (_event, state) => callback(state)),
});
