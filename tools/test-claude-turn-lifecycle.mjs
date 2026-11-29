import assert from "node:assert/strict";
import {interruptClaudeTurn} from "../runtime/claude-turn-lifecycle.mjs";

export async function testClaudeTurnLifecycle() {
  const setup = () => {
    let complete;
    const session = {busy: true, closed: false, turnFinished: new Promise(resolve => { complete = resolve; }), query: {interrupt: async () => {}}};
    let notices = 0;
    const options = {acknowledgementMs: 10, graceMs: 10,
      closeSession: target => { target.busy = false; target.closed = true; complete(); },
      onClosed: () => { notices++; },
    };
    return {session, options, complete: () => { session.busy = false; complete(); }, notices: () => notices};
  };
  for (const control of [async () => {}, () => new Promise(() => {}), async () => { throw new Error("closed channel"); }]) {
    const f = setup(); f.session.query.interrupt = control;
    assert.deepEqual(await interruptClaudeTurn(f.session, f.options), {interrupted: true, closed: true});
    assert.equal(f.session.busy, false); assert.equal(f.notices(), 1);
  }
  const normal = setup();
  normal.session.query.interrupt = async () => normal.complete();
  assert.deepEqual(await interruptClaudeTurn(normal.session, normal.options), {interrupted: true});
  assert.equal(normal.session.closed, false); assert.equal(normal.notices(), 0);
  assert.equal(normal.session.interruptedTurn, true);

  const idle = setup(); idle.complete();
  idle.session.query.interrupt = () => { throw new Error("Idle sessions must not be interrupted"); };
  assert.deepEqual(await interruptClaudeTurn(idle.session, idle.options), {});

  const next = setup();
  next.session.query.interrupt = async () => {
    next.complete();
    next.session.turnFinished = new Promise(() => {}); next.session.busy = true; next.session.interruptedTurn = false;
  };
  await interruptClaudeTurn(next.session, next.options);
  assert.equal(next.session.closed, false); assert.equal(next.session.busy, true);
  assert.equal(next.notices(), 0);
}
