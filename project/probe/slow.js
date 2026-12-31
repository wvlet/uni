// Probe only: each frame starts with 90 ms of work, so frames are slow but keep their order
(() => {
  const busy = 90
  let frames = 0; const t0 = performance.now()
  const work = () => {
    window.requestAnimationFrame(work)
    const end = performance.now() + busy; while (performance.now() < end);
    if (++frames === 20) console.log('SLOW PAGE: ' + Math.round((performance.now() - t0) / 20) + ' ms per frame')
  }
  window.requestAnimationFrame(work)
})()
