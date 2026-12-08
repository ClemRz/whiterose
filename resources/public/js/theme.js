// The paper chosen in the header's theme toggle (main.js remembers it),
// applied before the first paint so a dark choice never flashes light.
// No choice, or Auto: app.css follows the computer's setting.
try {
  const theme = window.localStorage.getItem('whiterose.theme');
  if (theme === 'light' || theme === 'dark') document.documentElement.dataset.theme = theme;
} catch { /* private mode: Auto */ }
