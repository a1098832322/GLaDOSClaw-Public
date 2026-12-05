(function () {
    const role = new URLSearchParams(location.search).get('role') || 'pet';
    if (role !== 'pet') return;
    const script = document.createElement('script');
    script.src = 'glados-pet://engine/current/engine.js';
    script.onload = () => window.dispatchEvent(new Event('pet-engine-ready'));
    script.onerror = () => { window.petEngineLoadError = true; };
    document.head.appendChild(script);
})();
