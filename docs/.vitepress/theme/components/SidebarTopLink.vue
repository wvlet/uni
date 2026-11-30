<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, withBase } from 'vitepress'

const route = useRoute()
// The Guide's main page is the top of the documentation, so it needs no link to itself
const isTop = computed(() => route.data.relativePath === 'guide/index.md')
</script>

<template>
  <div v-if="!isTop" class="sidebar-top-link">
    <a :href="withBase('/guide/')"><span aria-hidden="true">←</span> Documentation top</a>
  </div>
</template>

<style scoped>
/* Stays in view while the sidebar scrolls. Sticky offsets start inside the sidebar's padding, so
   cancel the padding on the mobile drawer to leave no gap above. */
.sidebar-top-link {
  position: sticky;
  top: -2rem;
  z-index: 2;
  margin: -2rem -2rem 0;
  padding: 1.25rem 2rem 0.75rem;
  background-color: var(--vp-sidebar-bg-color);
}

.sidebar-top-link a {
  font-size: 0.875rem;
  font-weight: 500;
  color: var(--vp-c-text-2);
  transition: color 0.25s;
}

.sidebar-top-link a:hover {
  color: var(--vp-c-brand-1);
}

@media (min-width: 60rem) {
  .sidebar-top-link {
    top: 0;
    margin-top: 0;
    padding: 0.75rem 2rem;
  }
}
</style>
