// Probe only: the main thread is busy 80 of every 100 ms, so frames are late but keep their order
(() => {
  const busy = 80, idle = 20
  const hog = () => { const end = performance.now() + busy; while (performance.now() < end); setTimeout(hog, idle) }
  hog()
  let frames = 0; const t0 = performance.now()
  const count = () => { if (++frames < 20) window.requestAnimationFrame(count); else console.log('SLOW PAGE: ' + Math.round((performance.now() - t0) / 20) + ' ms per frame') }
  window.requestAnimationFrame(count)
})()
