// Apply the saved favicon variant before the page finishes parsing.
(function () {
    try {
        if (window.localStorage.getItem('glados_theme') === 'light') {
            const favicon = document.getElementById('themeFavicon');
            if (favicon) favicon.href = '/img/glados-logo-light.png?v=20260821a';
        }
    } catch (error) {
        // A blocked storage area should not prevent the console from loading.
    }
})();
