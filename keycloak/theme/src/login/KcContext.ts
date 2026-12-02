import type { ExtendKcContext } from 'keycloakify/login'
import type { KcEnvName, ThemeName } from '../kc.gen'

export type KcContext = ExtendKcContext<
  { themeName: ThemeName; properties: Record<KcEnvName, string> },
  Record<never, never>
>
