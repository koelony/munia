import { Cloud } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import { GoogleSignInButton } from './ui/GoogleSignInButton'

export function CloudSignIn({ onClick, expired }: { onClick: () => void; expired: boolean }) {
  const { t } = useTranslation()
  return (
    <div className="cloud-card flex flex-col items-center gap-3 px-6 py-7 text-center">
      <span className="grid size-11 place-items-center rounded-full bg-accent/10 text-accent">
        <Cloud size={24} aria-hidden="true" />
      </span>
      <strong className="text-[16px]">{t('cloudPlan.signInTitle')}</strong>
      <p className="mb-1 max-w-[380px] text-[13px] leading-relaxed text-pretty text-text-secondary">
        {t(expired ? 'deviceRows.sessionEnded' : 'cloudPlan.signInNotice')}
      </p>
      <GoogleSignInButton onClick={onClick} />
    </div>
  )
}
