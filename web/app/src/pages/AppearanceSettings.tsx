import { Check } from 'lucide-react';
import { isDesktop, titleBar } from '@/desktop/desktop';
import { liquidGlassSupported } from '@/lib/liquidGlass';
import { ACCENTS, PLAYER_STYLES, useAppearance } from '@/state/appearance';
import { Toggle } from './IntegrationSettings';
import { settingsUi } from './settingsStyles';

const label = (value: string) => value.replace(/-/g, ' ').replace(/^./, (s) => s.toUpperCase());

/** A row of choices with the picked one raised, as the app's segmented buttons. */
function Segmented<T extends string>({ title, value, options, onChange }: { title: string; value: T; options: [T, string][]; onChange: (v: T) => void }) {
  return (
    <div className={`${settingsUi.row} flex-wrap gap-3`}>
      <span>{title}</span>
      <div className="ot-segmented" role="radiogroup" aria-label={title}>
        {options.map(([v, name]) => (
          <button key={v} role="radio" aria-checked={value === v} onClick={() => onChange(v)}>{name}</button>
        ))}
      </div>
    </div>
  );
}

export function AppearanceSettings() {
  const a = useAppearance();
  return (
    <>
      <section className={settingsUi.group} aria-label="Appearance">
        <Segmented title="Theme" value={a.mode} options={[['system', 'System'], ['light', 'Light'], ['dark', 'Dark']]} onChange={(mode) => a.update({ mode })} />
        <Toggle label="Pure black" detail="True black surfaces in dark mode." checked={a.pureBlack} onChange={(pureBlack) => a.update({ pureBlack })} />
        <Toggle
          label="Liquid Glass"
          detail={liquidGlassSupported() ? 'The player and floating buttons bend what’s behind them, like a lens.' : 'Needs Chrome or Edge. This browser keeps frosted glass.'}
          checked={a.liquidGlass && liquidGlassSupported()}
          onChange={(liquidGlass) => a.update({ liquidGlass })}
        />
        <Toggle label="Colors from artwork" detail="Let the playing song color NepTune." checked={a.artworkColors} onChange={(artworkColors) => a.update({ artworkColors })} />
        <Segmented
          title="Page color"
          value={a.pageTone}
          options={[['auto', 'Automatic'], ['dark', 'Dark'], ['light', 'Light']]}
          onChange={(pageTone) => a.update({ pageTone })}
        />
        <Toggle
          label="Accent glow on Home"
          detail="In dark mode, a soft glow of the accent color behind the top of Home. It follows the playing song when colors come from artwork."
          checked={a.homeGlow}
          onChange={(homeGlow) => a.update({ homeGlow })}
        />
        <fieldset className="ot-accent-picker hairline-[16px]">
          <legend>
            Accent color
            {a.artworkColors && <span>Picking one turns off colors from artwork.</span>}
          </legend>
          <div>
            {ACCENTS.map(([name, color]) => (
              <button key={color} aria-label={name} title={name} aria-pressed={!a.artworkColors && a.accent === color} onClick={() => a.update({ accent: color, artworkColors: false })} style={{ background: color }}>
                {!a.artworkColors && a.accent === color && <Check size={16} strokeWidth={3} />}
              </button>
            ))}
          </div>
        </fieldset>
      </section>
      <h3 className={settingsUi.sectionHeader}>Now Playing</h3>
      <section className={settingsUi.group} aria-label="Now Playing">
        <Segmented title="Background" value={a.playerBackground} options={[['mesh', 'Mesh'], ['gradient', 'Gradient'], ['echo', 'Echo glow']]} onChange={(playerBackground) => a.update({ playerBackground })} />
        <label className={settingsUi.controlRow}>
          Player style
          <select className={settingsUi.select} value={a.playerStyle} onChange={(e) => a.update({ playerStyle: e.target.value as typeof a.playerStyle })}>
            {PLAYER_STYLES.map((v) => <option key={v} value={v}>{label(v)}</option>)}
          </select>
        </label>
        <Toggle label="Animations" detail="Moving artwork, the player's waves and page motion. Your system's reduced-motion setting also applies." checked={a.motion} onChange={(motion) => a.update({ motion })} />
      </section>
      {/* Only where the page draws the buttons: macOS places its own. */}
      {titleBar === 'drawn' && (
        <>
          <h3 className={settingsUi.sectionHeader}>Window</h3>
          <section className={settingsUi.group} aria-label="Window">
            <Segmented title="Window buttons" value={a.windowButtons} options={[['left', 'Left, Mac style'], ['right', 'Right, Windows style']]} onChange={(windowButtons) => a.update({ windowButtons })} />
          </section>
        </>
      )}
      {!isDesktop && <p className={settingsUi.footer}>Saved in this browser. Wallpaper colors are in the Android app.</p>}
    </>
  );
}
