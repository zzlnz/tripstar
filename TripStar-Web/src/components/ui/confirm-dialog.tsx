import { useState } from 'react'
import { Button } from '@/components/ui/button'
import { AppIcon } from '@/components/ui/icon'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/overlay'

export interface ConfirmDialogProps {
  open: boolean
  onOpenChange: (open: boolean) => void
  title: string
  description?: React.ReactNode
  confirmText?: string
  cancelText?: string
  tone?: 'danger' | 'warning' | 'primary'
  loading?: boolean
  onConfirm: () => void | Promise<void>
}

/** Apple 风格二次确认弹窗：危险操作默认聚焦到安全「取消」按钮防误触。 */
export function ConfirmDialog({
  open,
  onOpenChange,
  title,
  description,
  confirmText = '确定',
  cancelText = '取消',
  tone = 'primary',
  loading = false,
  onConfirm,
}: ConfirmDialogProps) {
  const [submitting, setSubmitting] = useState(false)
  const busy = loading || submitting

  const handleOpenChange = (next: boolean) => {
    if (busy && !next) return
    onOpenChange(next)
  }

  const handleConfirm = async () => {
    if (busy) return
    setSubmitting(true)
    try {
      await onConfirm()
      onOpenChange(false)
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <Dialog open={open} onOpenChange={handleOpenChange}>
      <DialogContent
        className="tj-modal-scroll max-w-md"
        hideClose={busy}
        onEscapeKeyDown={(e) => {
          if (busy) e.preventDefault()
        }}
        onPointerDownOutside={(e) => {
          if (busy) e.preventDefault()
        }}
      >
        <div className="flex items-start gap-3.5">
          {tone !== 'primary' && (
            <span
              className={
                tone === 'danger'
                  ? 'mt-0.5 flex h-10 w-10 shrink-0 items-center justify-center rounded-full bg-[var(--apple-red-soft)] text-[var(--apple-danger-text)]'
                  : 'mt-0.5 flex h-10 w-10 shrink-0 items-center justify-center rounded-full bg-[var(--apple-orange-soft)] text-[var(--apple-warning-text)]'
              }
              aria-hidden="true"
            >
              <AppIcon name="ri-error-warning-fill" size="lg" />
            </span>
          )}
          <div className="min-w-0 flex-1">
            <DialogTitle className="text-xl">{title}</DialogTitle>
            {description && (
              <DialogDescription className="mt-1.5 text-base leading-relaxed text-ink-secondary">
                {description}
              </DialogDescription>
            )}
          </div>
        </div>

        <div className="mt-6 flex justify-end gap-2.5">
          <Button
            type="button"
            variant="secondary"
            disabled={busy}
            autoFocus={tone === 'danger'}
            onClick={() => handleOpenChange(false)}
          >
            {cancelText}
          </Button>
          <Button
            type="button"
            variant={tone === 'danger' ? 'danger' : tone === 'warning' ? 'warning' : 'primary'}
            disabled={busy}
            autoFocus={tone !== 'danger'}
            onClick={() => void handleConfirm()}
          >
            {busy ? '处理中…' : confirmText}
          </Button>
        </div>
      </DialogContent>
    </Dialog>
  )
}
