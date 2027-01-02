/**
 * "What's New" on the Home tab. One entry per release, newest first. Each change is an i18n
 * key under `whatsNew.` so the list follows the UI language; add both en and zh strings.
 */
export interface WhatsNewEntry {
  /** Release version without the leading "v", e.g. "1.0.0". */
  version: string
  /** i18n keys (under `whatsNew.`) for the changes in this release. */
  changeKeys: string[]
}

export const WHATS_NEW: WhatsNewEntry[] = [
  { version: '1.5.2', changeKeys: ['holdOnHome', 'deleteOnWebsite', 'keychainSync'] },
  { version: '1.5.1', changeKeys: ['macSettingsCrash'] },
  {
    version: '1.5.0',
    changeKeys: [
      'holdToTalk',
      'holdLiveText',
      'simplerCloudSignIn',
      'numbersAndSigns',
      'recordingFixes',
      'askWebSearch',
      'applyOffersCopy',
      'portableFolder',
    ],
  },
  {
    version: '1.4.1',
    changeKeys: [
      'windowsStartup',
      'muteFollowsOutput',
      'quietInBackground',
      'dictionaryToCloudSpeech',
      'highlightApply',
      'cloudSetupAndAllowance',
    ],
  },
  {
    version: '1.4.0',
    changeKeys: ['koelonyCloud', 'koelRelayPairing', 'cloudDictionary'],
  },
  {
    version: '1.3.1',
    changeKeys: [
      'windowsDesktop',
      'windowsFixes',
      'hkConversion',
      'selectionReview',
      'permissionsGuide',
    ],
  },
  { version: '1.3.0', changeKeys: ['renamedToMunia'] },
  {
    version: '1.2.2',
    changeKeys: [
      'hkCantoneseModel',
      'dictionaryToSpeech',
      'textBeforeCursor',
      'polishWritesDown',
      'polishLighterCommas',
      'pillMemory',
    ],
  },
  {
    version: '1.2.1',
    changeKeys: [
      'fasterCantoneseModels',
      'readyFirstDictation',
      'fastLanguageSwitching',
      'yourLanguages',
    ],
  },
  {
    version: '1.2.0',
    changeKeys: ['renamed', 'handsFree', 'pillAfterIdle', 'polishCutOff', 'ownKeystrokes'],
  },
  {
    version: '1.1.3',
    changeKeys: [
      'languageModels',
      'clipboardSafe',
      'typeAfterSwitch',
      'askReadsPages',
      'translateHighlight',
      'askSelectText',
      'polishFillers',
    ],
  },
  {
    version: '1.1.2',
    changeKeys: [
      'fasterSpeech',
      'fasterPaste',
      'fasterMic',
      'uiLanguages',
      'translatePane',
      'askHover',
      'siMode',
      'plainSpaces',
      'aboutPage',
    ],
  },
  {
    version: '1.1.1',
    changeKeys: [
      'askLanguage',
      'presetsEverywhere',
      'dictatedRequests',
      'spokenNumbers',
      'askClickThrough',
      'sourceIcons',
      'whatsNewPaging',
      'lighterApp',
    ],
  },
  {
    version: '1.1.0',
    changeKeys: [
      'webSearch',
      'askSources',
      'autoUpdate',
      'keepAccessibility',
      'copyPill',
      'translateLanguageLive',
      'pillMotion',
      'homeSetup',
      'shortcutRecording',
    ],
  },
  {
    version: '1.0.1',
    changeKeys: [
      'polishCorrections',
      'polishRequests',
      'polishCodeWords',
      'polishSpelledNames',
      'installWindow',
      'tutorialClose',
    ],
  },
  {
    version: '1.0.0',
    changeKeys: [
      'builtin',
      'ownServer',
      'qwen3Asr',
      'shortcuts',
      'translationLanguages',
      'languagePresets',
      'pill',
      'insights',
      'presets',
      'microphonePicker',
      'setupTutorial',
      'nativeGlass',
      'noHistory',
    ],
  },
]
