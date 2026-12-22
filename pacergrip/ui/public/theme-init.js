(function () {
  try {
    var saved = localStorage.getItem('pacergrip.theme');
    var theme =
      saved === 'dark' || saved === 'light' || saved === 'eyecare'
        ? saved
        : 'light';
    document.documentElement.setAttribute('data-theme', theme);
  } catch (_) {
    document.documentElement.setAttribute('data-theme', 'light');
  }
})();
