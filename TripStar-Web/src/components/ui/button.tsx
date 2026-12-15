import * as React from 'react'
import { Slot } from '@radix-ui/react-slot'
import { cva, type VariantProps } from 'class-variance-authority'
import { cn } from '@/lib/utils'

const buttonVariants = cva(
  'apple-press inline-flex items-center justify-center gap-1.5 whitespace-nowrap rounded-md text-md font-semibold focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40 focus-visible:ring-offset-1 focus-visible:ring-offset-surface disabled:pointer-events-none disabled:opacity-45',
  {
    variants: {
      variant: {
        primary: 'bg-primary text-white shadow-sm hover:bg-primary-hover',
        secondary:
          'border border-line bg-surface-soft/85 text-ink hover:bg-surface-soft hover:border-line-strong',
        soft: 'bg-primary-soft text-primary hover:bg-primary/15',
        ghost: 'text-ink-secondary hover:bg-surface-soft/80 hover:text-ink',
        danger: 'bg-apple-red text-white shadow-sm hover:opacity-90',
        warning: 'bg-apple-orange text-white shadow-sm hover:opacity-90',
      },
      size: {
        sm: 'h-8 rounded-[10px] px-3 text-sm',
        md: 'h-9 rounded-md px-4 text-md',
        lg: 'h-11 rounded-[14px] px-5 text-lg',
        icon: 'h-8 w-8 rounded-full',
      },
    },
    defaultVariants: {
      variant: 'primary',
      size: 'md',
    },
  }
)

export interface ButtonProps
  extends React.ButtonHTMLAttributes<HTMLButtonElement>,
    VariantProps<typeof buttonVariants> {
  asChild?: boolean
}

export const Button = React.forwardRef<HTMLButtonElement, ButtonProps>(
  ({ className, variant, size, asChild = false, ...props }, ref) => {
    const Comp = asChild ? Slot : 'button'
    return <Comp ref={ref} className={cn(buttonVariants({ variant, size }), className)} {...props} />
  }
)
Button.displayName = 'Button'
