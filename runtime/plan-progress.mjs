export function normalizePlanStepStatus(raw) {
  const status = String(raw || "").trim().toLowerCase().replace(/[ -]/g, "_");
  if (["done", "completed", "complete", "finished", "success"].includes(status)) return "completed";
  if (["in_progress", "inprogress", "running", "active", "working", "started"].includes(status)) return "in_progress";
  if (["failed", "error", "blocked"].includes(status)) return "failed";
  if (["skipped", "cancelled", "canceled", "deleted"].includes(status)) return "skipped";
  return "pending";
}

export function parsePlanSteps(entries) {
  if (!Array.isArray(entries)) return [];
  return entries.flatMap(entry => {
    if (typeof entry === "string") return entry.trim() ? [{step: entry.trim(), status: "pending"}] : [];
    if (!entry || typeof entry !== "object") return [];
    const text = (...keys) => keys.map(key => entry[key] == null ? "" : String(entry[key]).trim()).find(Boolean);
    const step = text("step", "content", "title", "subject", "description");
    return step ? [{step, status: normalizePlanStepStatus(text("status", "state")),
      ...(text("id", "taskId") ? {id: text("id", "taskId")} : {}),
      ...(text("activeForm", "active_form") ? {activeForm: text("activeForm", "active_form")} : {}),
      ...(text("priority") ? {priority: text("priority")} : {})}] : [];
  });
}

export function parsePlanChecklist(markdown) {
  let fence = null;
  const steps = [];
  for (const line of String(markdown || "").split(/\r?\n/)) {
    const marker = line.trimStart().match(/^(`{3,}|~{3,})(.*)$/);
    if (marker) {
      if (fence == null) fence = marker[1];
      else if (fence[0] === marker[1][0] && marker[1].length >= fence.length && !marker[2].trim()) fence = null;
      continue;
    }
    if (fence != null) continue;
    const match = line.match(/^\s*(?:[-*+]|\d+[.)])\s+\[([ xX/])\]\s+(.+)$/);
    if (match) steps.push({step: match[2].trim(), status: /x/i.test(match[1]) ? "completed" : match[1] === "/" ? "in_progress" : "pending"});
  }
  return steps;
}

export function advancePlanFocus(steps, name, activeForm, priority) {
  const index = steps.findIndex(step => step.step === name);
  const next = steps.map((step, i) => i === index
    ? {...step, status: "in_progress", activeForm, priority}
    : normalizePlanStepStatus(step.status) === "in_progress" ? {...step, status: "completed"} : step);
  if (index < 0) next.push({step: name, status: "in_progress", activeForm, priority});
  return next;
}
