/**
 * One tab at a time. Every tab of this browser has the same device id, so two on the relays at
 * once talk over each other: a press on the phone reaches the wrong one, and closing one says
 * goodbye for both. The turn is a Web Lock, which the browser passes on when its tab closes.
 */
export interface Turn {
  held(): boolean;
  /** Takes the turn from the tab that has it. */
  take(): void;
}

export function oneTab(name: string, onGain: () => void, onLose: () => void, locks: LockManager | undefined = navigator.locks): Turn {
  // No locks (an insecure address): every tab takes part, as if it were alone.
  if (!locks) {
    queueMicrotask(onGain);
    return { held: () => true, take: () => undefined };
  }
  let held = false;
  let queued: AbortController | null = null;
  const ask = (options: LockOptions) => {
    let mine = false;
    void locks
      .request(name, options, () => {
        mine = held = true;
        queued = null;
        onGain();
        return new Promise<void>(() => undefined);
      })
      .catch(() => {
        // Only a turn that was had can be lost; a place in the queue given up for [take] is not.
        if (!mine) return;
        held = false;
        onLose();
        wait();
      });
  };
  const wait = () => {
    queued = new AbortController();
    ask({ signal: queued.signal });
  };
  wait();
  return {
    held: () => held,
    take() {
      if (held) return;
      queued?.abort();
      queued = null;
      ask({ steal: true });
    },
  };
}
