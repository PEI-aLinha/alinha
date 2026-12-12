import type { ReactNode } from 'react'
import { cn } from '@alinha/ui'

const SIZES = { sm: 'size-[26px] text-[0.8125rem]', md: 'size-[30px] text-[0.9375rem]', lg: 'size-[52px] text-[1.625rem]' }

/** The assistant's round mark, «a». Decorative: what it marks is named in text. `children` replaces the letter. */
export function AssistantMark({ size = 'md', children = 'a' }: { size?: keyof typeof SIZES; children?: ReactNode }) {
  return (
    <span aria-hidden className={cn('grid flex-none place-items-center rounded-full bg-brand font-extrabold leading-none text-white', SIZES[size])}>
      {children}
    </span>
  )
}
