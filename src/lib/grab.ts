/** Takes hold of a control for a drag. Without preventDefault the browser marks the text the pointer crosses,
    and the next drag starts on that selection: it becomes drag and drop, and the control gets a pointercancel.
    preventDefault also keeps the focus away, which the wheel and the arrow keys need. */
export function grab(e: PointerEvent): void {
  const el = e.currentTarget as HTMLElement | SVGElement;
  e.preventDefault();
  el.focus({ preventScroll: true });
  el.setPointerCapture(e.pointerId);
}
