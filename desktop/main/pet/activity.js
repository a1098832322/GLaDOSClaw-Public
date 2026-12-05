const EVENT_ACTIVITY = Object.freeze({
    THINKING: 'thinking', TOOL_END: 'thinking', SUBAGENT_END: 'thinking', COLLABORATE_END: 'thinking',
    TOOL_START: 'tool', SUBAGENT_START: 'collaborating', SUBAGENT_CONTENT: 'collaborating',
    COLLABORATE_START: 'collaborating', COLLABORATE_AGENT: 'collaborating',
    COLLABORATE_AGENT_CHUNK: 'collaborating', COLLABORATE_ROUND: 'collaborating',
    CONTENT: 'responding', IMAGE_PROGRESS: 'media', IMAGE: 'media', VIDEO: 'media',
    STREAM_RETRY: 'retrying', MODEL_ROUTE: 'retrying', STREAM_INTERRUPTED: 'interrupted',
});
const ACTIVITIES = new Set(Object.values(EVENT_ACTIVITY));
const SEMANTICS = Object.freeze(['idle', 'running', 'waiting', 'review', 'failed', 'dragged', 'locked', 'disconnected', 'approval', 'question', 'thinking', 'tool', 'collaborating', 'responding', 'media', 'retrying', 'interrupted']);
function activityForEvent(type) { return Object.hasOwn(EVENT_ACTIVITY, type) ? EVENT_ACTIVITY[type] : null; }
function safeActivity(value) { return ACTIVITIES.has(value) ? value : null; }
function actionSemantic(snapshot, dragging) {
    if (dragging) return 'dragged';
    if (snapshot.attentionKind === 'approval') return 'approval';
    if (snapshot.attentionKind === 'question') return 'question';
    if (snapshot.presentation === 'running') return safeActivity(snapshot.activity) || 'running';
    return snapshot.presentation || 'idle';
}
module.exports = { SEMANTICS, activityForEvent, safeActivity, actionSemantic };
