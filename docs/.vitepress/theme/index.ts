import { h } from 'vue'
import DefaultTheme from 'vitepress/theme'
import type { Theme } from 'vitepress'
import BlogPostMeta from './components/BlogPostMeta.vue'
import ImageZoom from './components/ImageZoom.vue'
import SidebarTopLink from './components/SidebarTopLink.vue'
import UiGallery from './components/UiGallery.vue'
import UniHome from './UniHome.vue'
import { oldAnchorTarget } from './oldAnchors'
import { revealActiveSidebarLink } from './sidebarScroll'
import './custom.css'

export default {
  extends: DefaultTheme,
  // Show the date and author of blog posts above their content, let readers enlarge post images, and
  // link every sidebar back to the top of the documentation
  Layout: () =>
    h(DefaultTheme.Layout, null, {
      'doc-before': () => h(BlogPostMeta),
      'sidebar-nav-before': () => h(SidebarTopLink),
      'layout-bottom': () => h(ImageZoom)
    }),
  enhanceApp({ app, router, siteData }) {
    // <UiGallery story="overlays/menu" /> embeds the uni-ui gallery in a page
    app.component('UiGallery', UiGallery)
    // <UniHome /> renders the top page (docs/index.md)
    app.component('UniHome', UniHome)
    if (typeof window === 'undefined') return
    const redirect = () => {
      const target = oldAnchorTarget(siteData.value.base, window.location.pathname, window.location.hash)
      if (target) router.go(target, { replace: true })
    }
    // Runs after the initial load too, which goes through router.go
    const previous = router.onAfterRouteChange
    router.onAfterRouteChange = async (to) => {
      await previous?.(to)
      redirect()
      revealActiveSidebarLink()
    }
    window.addEventListener('hashchange', redirect)
  }
} satisfies Theme
