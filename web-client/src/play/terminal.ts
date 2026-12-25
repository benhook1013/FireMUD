/** A plain text window: server text above, one input line below. */

const MAX_LINES = 2_000;
const MAX_HISTORY = 100;

export class Terminal {
  readonly #output: HTMLElement;
  readonly #input: HTMLInputElement;
  readonly #history: string[] = [];
  #historyAt = 0;

  constructor(
    output: HTMLElement,
    form: HTMLFormElement,
    input: HTMLInputElement,
    send: (line: string) => boolean
  ) {
    this.#output = output;
    this.#input = input;
    form.addEventListener('submit', (event) => {
      event.preventDefault();
      const line = input.value.trim();
      if (!line || !send(line)) return;
      input.value = '';
      this.#sent(line);
    });
    input.addEventListener('keydown', (event) => {
      if (event.key === 'ArrowUp') this.#recall(-1, event);
      if (event.key === 'ArrowDown') this.#recall(1, event);
    });
  }

  /** Always text, never markup, whatever the server sends. */
  print(text: string): void {
    const output = this.#output;
    const following =
      output.scrollHeight - output.scrollTop - output.clientHeight < 40;
    const entry = document.createElement('div');
    entry.textContent = text;
    output.append(entry);
    while (output.childElementCount > MAX_LINES) {
      output.firstElementChild?.remove();
    }
    // A player reading back is not pulled down by new text.
    if (following) output.scrollTop = output.scrollHeight;
  }

  clear(): void {
    this.#output.replaceChildren();
    this.#input.value = '';
    this.#history.length = 0;
    this.#historyAt = 0;
  }

  focus(): void {
    this.#input.focus();
  }

  #sent(line: string): void {
    // A Telnet habit could put a password after LOGIN or LOGON; it is neither shown nor kept.
    const login = /^log[io]n\b/i.exec(line);
    if (login) {
      this.print(`> ${login[0].toUpperCase()}`);
      return;
    }
    this.print(`> ${line}`);
    if (this.#history.at(-1) !== line) this.#history.push(line);
    if (this.#history.length > MAX_HISTORY) this.#history.shift();
    this.#historyAt = this.#history.length;
  }

  #recall(step: number, event: KeyboardEvent): void {
    const at = this.#historyAt + step;
    if (at < 0 || at > this.#history.length) return;
    event.preventDefault();
    this.#historyAt = at;
    this.#input.value = this.#history[at] ?? '';
  }
}
