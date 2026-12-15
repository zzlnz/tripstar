import * as React from 'react'
import * as DialogPrimitive from '@radix-ui/react-dialog'
import * as TabsPrimitive from '@radix-ui/react-tabs'
import { AppIcon } from '@/components/ui/icon'
import { cn } from '@/lib/utils'

export const Dialog = DialogPrimitive.Root
export const DialogTrigger = DialogPrimitive.Trigger
export const DialogClose = DialogPrimitive.Close

export const DialogContent = ({
  className,
  children,
  hideClose,
  ...props
}: React.ComponentPropsWithoutRef<typeof DialogPrimitive.Content> & { hideClose?: boolean }) => (
  <DialogPrimitive.Portal>
    <DialogPrimitive.Overlay className="fixed inset-0 z-40 bg-black/40 backdrop-blur-[6px] transition-opacity" />
    <DialogPrimitive.Content
      className={cn(
        'apple-glass-strong fixed left-1/2 top-1/2 z-50 w-[calc(100vw-32px)] max-w-lg -translate-x-1/2 -translate-y-1/2 rounded-xl border border-[var(--apple-glass-border)] p-6 shadow-xl outline-none animate-scale-in',
        className
      )}
      {...props}
    >
      {children}
      {!hideClose && (
        <DialogPrimitive.Close
          aria-label="关闭弹窗"
          className="apple-press absolute right-4 top-4 flex h-7 w-7 items-center justify-center rounded-full bg-surface-soft text-ink-secondary hover:bg-line-strong/30 hover:text-ink"
        >
          <AppIcon name="ri-close-line" size="md" />
        </DialogPrimitive.Close>
      )}
    </DialogPrimitive.Content>
  </DialogPrimitive.Portal>
)

export const DialogTitle = ({
  className,
  ...props
}: React.ComponentPropsWithoutRef<typeof DialogPrimitive.Title>) => (
  <DialogPrimitive.Title className={cn('pr-8 text-xl font-bold tracking-tight text-ink', className)} {...props} />
)

export const DialogDescription = ({
  className,
  ...props
}: React.ComponentPropsWithoutRef<typeof DialogPrimitive.Description>) => (
  <DialogPrimitive.Description className={cn('mt-1 text-md text-ink-secondary', className)} {...props} />
)

export const Tabs = TabsPrimitive.Root
export const TabsContent = TabsPrimitive.Content

/** iOS Segmented Control 风格分段槽 */
export const TabsList = ({
  className,
  ...props
}: React.ComponentPropsWithoutRef<typeof TabsPrimitive.List>) => (
  <TabsPrimitive.List
    className={cn(
      'inline-flex items-center gap-1 rounded-[12px] bg-surface-soft/90 p-1',
      className
    )}
    {...props}
  />
)

export const TabsTrigger = ({
  className,
  ...props
}: React.ComponentPropsWithoutRef<typeof TabsPrimitive.Trigger>) => (
  <TabsPrimitive.Trigger
    className={cn(
      'apple-press inline-flex items-center justify-center gap-1.5 rounded-[9px] px-3.5 py-1.5 text-md font-semibold text-ink-secondary data-[state=active]:bg-surface data-[state=active]:text-ink data-[state=active]:shadow-sm hover:text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40',
      className
    )}
    {...props}
  />
)
