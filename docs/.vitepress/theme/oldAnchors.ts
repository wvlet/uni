// The UI docs used to be two long pages, /dom/ (RxElement) and /dom/ui (uni-ui). Their sections now
// have pages of their own; send links to an old section to its new home. Unlisted anchors stay put.
// UniTest was one page, /core/unitest; its '' entry forwards links without an anchor.
const rx = (hash: string) => ['dom/rxelement', hash] as const
const OLD_ANCHORS: Record<string, Record<string, readonly [string, string]>> = {
  'dom/': {
    components: rx('components'),
    rxelement: rx('rxelement'),
    rxcomponent: rx('rxcomponent'),
    'html-dsl': rx('html-dsl'),
    tags: rx('tags'),
    attributes: rx('attributes'),
    events: rx('events'),
    'inline-styles-and-css': rx('inline-styles-and-css'),
    conditionals: rx('conditionals'),
    svg: rx('svg'),
    reactivity: rx('reactivity'),
    'embedding-rx': rx('embedding-rx'),
    'lists-that-update-item-by-item': rx('lists-that-update-item-by-item'),
    'two-way-form-binding': rx('two-way-form-binding'),
    'mounting-and-teardown': rx('mounting-and-teardown'),
    'browser-integrations': rx('browser-integrations'),
    'persisting-values-with-storage': rx('persisting-values-with-storage'),
    'enter-in-text-fields': rx('enter-in-text-fields'),
    'resizable-panes': rx('resizable-panes'),
    'testing-components': ['dom/testing', ''],
    querying: ['dom/testing', 'querying'],
    'firing-events': ['dom/testing', 'firing-events'],
    waiting: ['dom/testing', 'waiting'],
    'checking-aria-patterns': ['dom/testing', 'checking-aria-patterns']
  },
  'dom/ui': {
    setup: ['dom/', 'setup'],
    components: ['dom/controls', ''],
    overlays: ['dom/overlays', ''],
    collections: ['dom/collections', ''],
    dock: ['dom/layout', 'dock'],
    changes: ['dom/changes', ''],
    agents: ['dom/agents', ''],
    parts: ['dom/changes', 'parts'],
    themes: ['dom/theming', ''],
    testing: ['dom/testing', 'testing-uni-ui-components'],
    'checking-aria-patterns': ['dom/testing', 'checking-aria-patterns']
  },
  'core/unitest': {
    '': ['unitest/', ''],
    'quick-start': ['unitest/', ''],
    'assertions-in-unitest': ['unitest/', 'assertion-cheat-sheet'],
    'writing-tests': ['unitest/organizing', ''],
    'basic-test-structure': ['unitest/organizing', 'basic-test-structure'],
    'nested-tests': ['unitest/organizing', 'nested-tests'],
    assertions: ['unitest/assertions', ''],
    equality: ['unitest/assertions', 'equality'],
    'null-checks': ['unitest/assertions', 'null-checks'],
    'defined-and-empty': ['unitest/assertions', 'defined-and-empty'],
    'collection-assertions': ['unitest/assertions', 'collection-assertions'],
    'comparing-results': ['unitest/results', ''],
    'string-assertions': ['unitest/assertions', 'string-assertions'],
    'pattern-matching': ['unitest/assertions', 'pattern-matching'],
    'reference-equality': ['unitest/assertions', 'reference-equality'],
    'floating-point-comparisons': ['unitest/assertions', 'floating-point-comparisons'],
    'exception-testing': ['unitest/assertions', 'exception-testing'],
    'boolean-assertions': ['unitest/assertions', 'boolean-assertions'],
    'rx-subscription-leaks': ['unitest/async', 'rx-subscription-leaks'],
    'testing-error-paths': ['unitest/logs', ''],
    'test-control': ['unitest/organizing', 'test-control'],
    'skip-tests': ['unitest/organizing', 'skip-tests'],
    'pending-tests': ['unitest/organizing', 'pending-tests'],
    'flaky-tests': ['unitest/organizing', 'flaky-tests'],
    'cancel-and-ignore': ['unitest/organizing', 'cancel-and-ignore'],
    'platform-detection': ['unitest/organizing', 'platform-detection'],
    'test-tags': ['unitest/organizing', 'test-tags'],
    'selecting-tests-by-tag': ['unitest/organizing', 'selecting-tests-by-tag'],
    'design-integration': ['unitest/fixtures', 'design-integration'],
    'lifecycle-hooks': ['unitest/fixtures', 'lifecycle-hooks'],
    'reusable-fixtures': ['unitest/fixtures', 'reusable-fixtures'],
    'per-test-resources': ['unitest/fixtures', 'per-test-resources'],
    'combining-fixtures': ['unitest/fixtures', 'combining-fixtures'],
    'hooks-in-fixtures': ['unitest/fixtures', 'hooks-in-fixtures'],
    'property-based-testing': ['unitest/property', ''],
    generators: ['unitest/property', 'generators'],
    'arbitrary-and-derivation': ['unitest/property', 'arbitrary-and-derivation'],
    shrinking: ['unitest/property', 'shrinking'],
    'preconditions-with-implies': ['unitest/property', 'preconditions-with-implies'],
    'statistics-classify-and-collect': ['unitest/property', 'statistics-classify-and-collect'],
    configuration: ['unitest/property', 'configuration'],
    'fuzz-testing': ['unitest/fuzzing', ''],
    'typed-values-with-fuzzgen': ['unitest/fuzzing', 'typed-values-with-fuzzgen'],
    'shrinking-trees': ['unitest/fuzzing', 'shrinking-trees'],
    'feature-guidance': ['unitest/fuzzing', 'feature-guidance'],
    'slow-inputs': ['unitest/fuzzing', 'slow-inputs'],
    'longer-runs': ['unitest/fuzzing', 'longer-runs'],
    'running-tests': ['unitest/running', ''],
    'sbt-commands': ['unitest/running', 'sbt-commands'],
    'test-output': ['unitest/running', 'test-output'],
    'best-practices': ['unitest/organizing', 'best-practices'],
    'cross-platform-support': ['unitest/', 'cross-platform-support'],
    package: ['unitest/', '']
  }
}

// The new URL for an old page or anchor, or undefined to stay on the page
export function oldAnchorTarget(base: string, pathname: string, hash: string): string | undefined {
  if (!pathname.startsWith(base)) return undefined
  const page = pathname
    .slice(base.length)
    .replace(/\.html$/, '')
    .replace(/(^|\/)index$/, '$1')
    .replace(/^dom$/, 'dom/')
  const target = OLD_ANCHORS[page]?.[decodeURIComponent(hash.slice(1))]
  if (!target) return undefined
  const [path, anchor] = target
  return `${base}${path}${anchor ? `#${anchor}` : ''}`
}
