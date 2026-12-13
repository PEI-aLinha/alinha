import '@testing-library/jest-dom/vitest'
import { cleanup, configure } from '@testing-library/react'
import { afterEach } from 'vitest'

// The default 1 s for findBy*/waitFor is too tight for the assistant pages on a loaded CI runner
// (the shell and every plugin run their suites in parallel): tests passed or failed at random.
const ASYNC_UTIL_TIMEOUT_MS = 5000
configure({ asyncUtilTimeout: ASYNC_UTIL_TIMEOUT_MS })

// Without vitest globals, Testing Library cannot unmount between tests by itself.
afterEach(cleanup)
