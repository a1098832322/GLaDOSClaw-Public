// GLaDOS Web Console - Core Class Definition
// The class with constructor and fields. All methods are added via prototype in separate files.

class GLaDOSConsole {
    constructor() {
        this.currentPage = 'chat';
        this.chatSessionId = localStorage.getItem('glados_chat_session') || 'web:default';
        this.allSessions = [];
        this.sessionPreferences = new Map();
        this.currentSessionPage = 1;
        this._botHistoryRefreshTimer = null;
        this._botHistoryRefreshKey = null;
        this._botHistoryRefreshSignature = '';
        this._botHistoryRefreshInFlight = false;
        this._navigationVersion = 0;
        this._lastFocusedElement = null;
        this.init();
    }
    pendingFiles = [];
    currentAbortController = null;
    activeChatSessionId = null;
}
