/** Google Translate's codes, the same as LyricsTranslator.LANGUAGE_CODES in the Android app. */
const CODES =
  'ar,en,fr,es,de,it,pt,ru,tr,fa,ur,hi,bn,pa,ta,te,ml,kn,mr,gu,ne,si,my,km,lo,th,' +
  'vi,id,ms,tl,zh-CN,zh-TW,ja,ko,nl,sv,no,da,fi,pl,cs,sk,hu,ro,bg,hr,sr,sl,uk,be,el,he,' +
  'am,sw,ha,yo,ig,so,af,ca,eu,gl,is,ga,lt,lv,et,mk,sq,az,ka,hy,kk,uz,mn,yi,la,eo';

/** The names Google uses, where the browser's own name for a code differs. */
const NAMES: Record<string, string> = {
  bn: 'Bengali',
  tl: 'Filipino',
  'zh-CN': 'Chinese (Simplified)',
  'zh-TW': 'Chinese (Traditional)',
};

const names = new Intl.DisplayNames(['en'], { type: 'language' });

/** Every language the lyrics can be translated into, A to Z by name. */
export const TRANSLATION_LANGUAGES = CODES.split(',')
  .map((code) => ({ code, name: NAMES[code] ?? names.of(code) ?? code }))
  .sort((a, b) => a.name.localeCompare(b.name));
