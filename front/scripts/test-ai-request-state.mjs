import test from 'node:test';
import assert from 'node:assert/strict';
import { AiRequestGate } from '../lib/ai-request-state.ts';
test('base/key/model edit invalidates old callback', () => { const gate=new AiRequestGate(); const token=gate.begin(); gate.invalidate(); assert.equal(gate.current(token),false); });
test('new request invalidates previous response', () => { const gate=new AiRequestGate(); const first=gate.begin(), next=gate.begin(); assert.equal(gate.current(first),false); assert.equal(gate.current(next),true); });
test('primary/fallback ownership is isolated', () => { const main=new AiRequestGate(), backup=new AiRequestGate(); const a=main.begin(), b=backup.begin(); main.invalidate(); assert.equal(main.current(a),false); assert.equal(backup.current(b),true); });
