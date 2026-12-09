import { Laptop, Smartphone, Tv, Watch } from 'lucide-react';
import { meant, type Device } from './session';

/** The line a device's song shows under its name: "Song · Artist", or what it's doing instead. */
export const doing = (d: Device): string | null => {
  const s = d.state;
  if (!s) return null;
  if (!s.track) return s.private ? 'Playing something of its own' : null;
  const what = [s.track.title, s.track.artist].filter(Boolean).join(' · ');
  return meant(s) ? what : `Paused · ${what}`;
};

export const DeviceIcon = ({ form, size = 20 }: { form: string; size?: number }) =>
  form === 'web' || form === 'desktop' ? <Laptop size={size} /> : form === 'watch' ? <Watch size={size} /> : form === 'tv' ? <Tv size={size} /> : <Smartphone size={size} />;
