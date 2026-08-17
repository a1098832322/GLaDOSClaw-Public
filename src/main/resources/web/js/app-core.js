// GLaDOS Web Console - Core Class Definition
// The class with constructor and fields. All methods are added via prototype in separate files.

class GLaDOSConsole {
    constructor() {
        this.currentPage = 'chat';
        this.chatSessionId = localStorage.getItem('glados_chat_session') || 'web:default';
        this.allSessions = [];
        this.currentSessionPage = 1;
        this.authToken = localStorage.getItem('glados_token') || null;
        this.init();
    }
    pendingFiles = [];
    currentAbortController = null;
}
