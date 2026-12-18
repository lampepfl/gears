package gears.async.io.shareable

import java.util.concurrent.atomic.AtomicLong

/** Packs a handle's lifecycle state and in-flight work count into a single 64-bit word so both can be updated
  * atomically: the state occupies the top byte and the claimed work count occupies the lower 56 bits.
  */
object HandleState {
  inline val UnenteredState = 0
  inline val OpenState = 1
  inline val ClosingState = 2
  inline val ClosedState = 3
  type State = UnenteredState.type | OpenState.type | ClosingState.type | ClosedState.type

  def showState(state: State): String =
    state match
      case UnenteredState => "Unentered"
      case OpenState      => "Open"
      case ClosingState   => "Closing"
      case ClosedState    => "Closed"

  private inline val StateShift = 56

  /** Maximum concurrent work claims and bitmask for extracting the claim count from the packed word. */
  inline val MaxClaimed = 0x00ffffffffffffffL

  private inline def stateOf(word: Long): Int = (word >>> StateShift).toInt
  private inline def claimedOf(word: Long): Long = word & MaxClaimed
  private inline def wordOf(state: Int, claimed: Long): Long = (state.toLong << StateShift) | claimed

  /** Base class holding a handle's packed state and claimed-work word (initially `UnenteredState` with `0` claims),
    * providing atomic state transitions and work-claim coordination against closing.
    */
  abstract class Holder {
    private val word = AtomicLong(wordOf(UnenteredState, 0L))

    final def getState: State = stateOf(word.get()).asInstanceOf[State]

    /** Current number of active work claims on this handle. */
    final def claimedWork: Long = claimedOf(word.get())

    /** Atomically transitions the state from `expected` to `newState` while preserving the claimed work count. */
    final def compareAndSetState(expected: State, newState: State): Boolean =
      var result = false
      var done = false
      while !done do
        val current = word.get()
        if stateOf(current) != expected then done = true
        else if word.compareAndSet(current, wordOf(newState, claimedOf(current))) then
          result = true
          done = true
      result

    /** Atomically increments the claimed work count if the handle is open. Returns the observed state (`OpenState` if
      * the claim succeeded).
      */
    protected final def claimIfOpen(): State =
      var found: Int = UnenteredState
      var done = false
      while !done do
        val current = word.get()
        found = stateOf(current)
        if found != OpenState then done = true
        else if claimedOf(current) == MaxClaimed then throw new IllegalStateException("Too much work claimed")
        else done = word.compareAndSet(current, current + 1)
      found.asInstanceOf[State]

    /** Releases a work claim acquired with `claimIfOpen` (allowed even while closing). Returns `true` if the handle is
      * closing and this was the last claim, indicating the caller must finish closing the handle.
      */
    protected final def releaseClaimed(): Boolean =
      var last = false
      var done = false
      while !done do
        val current = word.get()
        if claimedOf(current) == 0 then
          throw new IllegalStateException(s"Releasing work when none is claimed (${showState(getState)})")
        else if word.compareAndSet(current, current - 1) then
          last = stateOf(current) == ClosingState && claimedOf(current) == 1
          done = true
      last

    /** Transitions an open handle to `ClosingState`. Returns the observed state and, if it was `OpenState`, whether no
      * work was claimed (`idle = true`, meaning the caller closes it immediately; otherwise the last `releaseClaimed`
      * does).
      */
    protected final def beginClose(): (found: State, idle: Boolean) =
      var found: Int = UnenteredState
      var idle = false
      var done = false
      while !done do
        val current = word.get()
        found = stateOf(current)
        if found != OpenState then done = true
        else if word.compareAndSet(current, wordOf(ClosingState, claimedOf(current))) then
          idle = claimedOf(current) == 0
          done = true
      (found.asInstanceOf[State], idle)
  }
}
