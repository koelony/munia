import googleSignInLight from '../../assets/google-sign-in-light.png'

export function GoogleSignInButton({ onClick }: { onClick: () => void }) {
  return (
    <button type="button" className="google-sign-in" onClick={onClick}>
      <img src={googleSignInLight} width={180} height={40} alt="Sign in with Google" />
    </button>
  )
}
