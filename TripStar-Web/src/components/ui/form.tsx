import * as React from 'react'
import { cn } from '@/lib/utils'

export const Input = React.forwardRef<HTMLInputElement, React.InputHTMLAttributes<HTMLInputElement>>(
  ({ className, type = 'text', ...props }, ref) => (
    <input ref={ref} type={type} className={cn('tj-input', className)} {...props} />
  )
)
Input.displayName = 'Input'

export const Textarea = React.forwardRef<
  HTMLTextAreaElement,
  React.TextareaHTMLAttributes<HTMLTextAreaElement>
>(({ className, ...props }, ref) => (
  <textarea
    ref={ref}
    className={cn('tj-input min-h-[84px] resize-y leading-relaxed', className)}
    {...props}
  />
))
Textarea.displayName = 'Textarea'

export const Label = React.forwardRef<HTMLLabelElement, React.LabelHTMLAttributes<HTMLLabelElement>>(
  ({ className, ...props }, ref) => <label ref={ref} className={cn('tj-label', className)} {...props} />
)
Label.displayName = 'Label'

export const Badge = ({
  className,
  tone = 'neutral',
  children,
}: {
  className?: string
  tone?: 'neutral' | 'primary' | 'success' | 'warning' | 'danger' | 'accent'
  children: React.ReactNode
}) => {
  const tones: Record<string, string> = {
    neutral: 'bg-surface-soft text-ink-secondary border-transparent',
    primary: 'bg-primary-soft text-primary border-transparent',
    success: 'bg-[var(--apple-green-soft)] text-[var(--apple-success-text)] border-transparent',
    warning: 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)] border-transparent',
    danger: 'bg-[var(--apple-red-soft)] text-[var(--apple-danger-text)] border-transparent',
    accent: 'bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)] border-transparent',
  }
  return (
    <span
      className={cn(
        'inline-flex items-center gap-1 rounded-pill border px-2.5 py-0.5 text-sm font-semibold leading-5',
        tones[tone],
        className
      )}
    >
      {children}
    </span>
  )
}
