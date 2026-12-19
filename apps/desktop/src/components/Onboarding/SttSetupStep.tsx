import type { ComponentProps } from 'react'
import { SPEECH_SERVICE } from '../Speech/services'
import { EngineSetupStep } from './EngineSetupStep'

export function SttSetupStep(props: Omit<ComponentProps<typeof EngineSetupStep>, 'service'>) {
  return <EngineSetupStep service={SPEECH_SERVICE} {...props} />
}
