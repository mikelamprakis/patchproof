// Friendly schedules for scheduled triggers, stored as Spring cron (sec min hour day month weekday).

export type Frequency = "DAILY" | "WEEKDAYS" | "WEEKLY" | "CUSTOM";
export type Schedule = { frequency: Frequency; time: string; weekday: string; cron: string };

export const WEEKDAYS: { value: string; label: string }[] = [
  { value: "MON", label: "Monday" },
  { value: "TUE", label: "Tuesday" },
  { value: "WED", label: "Wednesday" },
  { value: "THU", label: "Thursday" },
  { value: "FRI", label: "Friday" },
  { value: "SAT", label: "Saturday" },
  { value: "SUN", label: "Sunday" },
];

const SIMPLE = /^0 (\d{1,2}) (\d{1,2}) \* \* (\*|MON-FRI|MON|TUE|WED|THU|FRI|SAT|SUN)$/;

const pad = (n: string) => n.padStart(2, "0");

/** Reads a stored cron back into the form; anything the presets cannot express is CUSTOM. */
export function parseCron(cron: string | null): Schedule {
  const m = cron ? SIMPLE.exec(cron.trim()) : null;
  if (!m || Number(m[1]) > 59 || Number(m[2]) > 23) {
    return { frequency: cron ? "CUSTOM" : "DAILY", time: "06:00", weekday: "MON", cron: cron ?? "0 0 6 * * *" };
  }
  const time = `${pad(m[2])}:${pad(m[1])}`;
  if (m[3] === "*") return { frequency: "DAILY", time, weekday: "MON", cron: cron! };
  if (m[3] === "MON-FRI") return { frequency: "WEEKDAYS", time, weekday: "MON", cron: cron! };
  return { frequency: "WEEKLY", time, weekday: m[3], cron: cron! };
}

export function toCron(s: Schedule): string {
  if (s.frequency === "CUSTOM") return s.cron.trim();
  const [h, m] = (s.time || "06:00").split(":").map((x) => String(Number(x)));
  const day = s.frequency === "DAILY" ? "*" : s.frequency === "WEEKDAYS" ? "MON-FRI" : s.weekday;
  return `0 ${m} ${h} * * ${day}`;
}

export function describeSchedule(cron: string | null, timezone: string): string {
  const s = parseCron(cron);
  const tz = timezone === "UTC" ? "UTC" : timezone.replace(/_/g, " ");
  switch (s.frequency) {
    case "DAILY":
      return `Every day at ${s.time} (${tz})`;
    case "WEEKDAYS":
      return `Weekdays at ${s.time} (${tz})`;
    case "WEEKLY":
      return `Every ${WEEKDAYS.find((d) => d.value === s.weekday)?.label ?? s.weekday} at ${s.time} (${tz})`;
    default:
      return `Cron ${cron} (${tz})`;
  }
}

export function describePoll(minutes: number | null): string {
  if (!minutes) return "—";
  if (minutes % 1440 === 0) return minutes === 1440 ? "every day" : `every ${minutes / 1440} days`;
  if (minutes % 60 === 0) return minutes === 60 ? "every hour" : `every ${minutes / 60} hours`;
  return `every ${minutes} minutes`;
}

export function timezones(): string[] {
  const intl = Intl as unknown as { supportedValuesOf?: (key: string) => string[] };
  const zones = intl.supportedValuesOf?.("timeZone") ?? [];
  return zones.includes("UTC") ? zones : ["UTC", ...zones];
}

export function browserTimezone(): string {
  return Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
}
