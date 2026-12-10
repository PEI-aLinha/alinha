import js from '@eslint/js'
import tseslint from 'typescript-eslint'
import pluginBoundaries from './eslint-rules/plugin-boundaries.js'

export default tseslint.config(
  {
    ignores: [
      '**/dist/**',
      '**/build/**',
      '**/node_modules/**',
      // Local Python virtualenvs in ai-service/ and workers/ (#226).
      '**/.venv/**',
      '**/__pycache__/**',
      '**/*.generated.ts',
      // Keycloakify: generated entry point and the Keycloak scripts it copies for `vite dev`.
      'frontend/keycloak-theme/src/kc.gen.tsx',
      'frontend/keycloak-theme/public/keycloakify-dev-resources/**',
    ],
  },
  js.configs.recommended,
  ...tseslint.configs.recommended,
  {
    // Build scripts, local ESLint rules and their tests run in Node.
    files: ['scripts/**/*.{js,mjs}', 'eslint-rules/**/*.js'],
    languageOptions: { globals: { console: 'readonly', process: 'readonly', structuredClone: 'readonly' } },
  },
  {
    // k6 scripts (perf/): run by k6, not by Node or the browser — it provides `__ENV` and `console`.
    files: ['perf/**/*.js'],
    languageOptions: { globals: { __ENV: 'readonly', console: 'readonly' } },
  },
  {
    // Architecture rule on the frontend: a plugin may only import the SDK,
    // the design system and the API client — never another plugin or the shell.
    // See eslint-rules/plugin-boundaries.js (tests: eslint-rules/plugin-boundaries.test.js).
    // Every extension Vite, TypeScript or Node will load, so no file type escapes the rule.
    files: ['plugins/**/frontend/**/*.{js,jsx,mjs,cjs,ts,tsx,mts,cts}'],
    plugins: { alinha: { rules: { 'plugin-boundaries': pluginBoundaries } } },
    // root: this folder, so the rule works wherever ESLint runs from (e.g. an IDE with one plugin open).
    rules: { 'alinha/plugin-boundaries': ['error', { root: import.meta.dirname }] },
  },
)
