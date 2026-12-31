// Probe only: the page's main thread is busy 40 of every 50 ms, and each frame comes 60 ms late
(() => {
  const busy = 40, idle = 10, late = 60
  const hog = () => { const end = performance.now() + busy; while (performance.now() < end); setTimeout(hog, idle) }
  hog()
  const raf = window.requestAnimationFrame.bind(window), caf = window.cancelAnimationFrame.bind(window)
  const ids = new Map(); let n = 1e6
  window.requestAnimationFrame = f => {
    const id = ++n
    ids.set(id, { timer: setTimeout(() => ids.set(id, { frame: raf(t => { ids.delete(id); f(t) }) }), late) })
    return id
  }
  window.cancelAnimationFrame = id => {
    const v = ids.get(id); ids.delete(id)
    if (v) v.frame ? caf(v.frame) : clearTimeout(v.timer)
  }
  let frames = 0; const t0 = performance.now()
  const count = () => { if (++frames < 20) window.requestAnimationFrame(count); else console.log('SLOW PAGE: ' + Math.round((performance.now() - t0) / 20) + ' ms per frame') }
  window.requestAnimationFrame(count)
})()
