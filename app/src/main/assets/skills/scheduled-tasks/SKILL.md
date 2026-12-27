---
name: scheduled-tasks
description: "Schedule tasks on this phone in cl0udly: run a prompt later, once, daily or weekly, or list, change and cancel scheduled tasks. Use whenever the user asks to schedule, remind, automate or repeat something at a time, asks what is scheduled, or wants a task changed or cancelled."
---

# Scheduled tasks

The phone app keeps a list of scheduled tasks. At its time, cl0udly starts by itself, opens a new chat in the task's
folder and sends the task's prompt to the agent. The phone tools do this from any chat:

- `phone_schedule_task` — create a task, or update one by passing its `id`
- `phone_list_scheduled_tasks` — see every task: id, title, time, repeat/day, next run, folder, prompt
- `phone_cancel_scheduled_task` — remove a task by `id` (or title)

## Creating or changing one

1. If the user didn't say when, what, or how often, ask only for what is missing. Don't guess the time.
2. Work out the prompt with the user. The run has no memory of this conversation, so the prompt must be
   complete instructions: what to do, where, which files or project, how to know it worked, and what to report.
   Write it in the user's language.
3. Times are the phone's local time. Use `hour` (0–23) and `minute` (0–59), or `in_minutes` (1–1440) for
   "in 10 minutes". `repeat` is `once` (default), `daily` or `weekly`; for `weekly` pass `day` with
   Calendar.DAY_OF_WEEK (1 = Sunday … 7 = Saturday). `directory` is the absolute folder of the chat the task
   opens; leave it out for `/root/chats`, or pass the current project's folder when the task belongs to a project.
4. Call `phone_schedule_task`. It returns the task id and next run. Tell the user in one short line what was
   scheduled and when.
5. To change a task, find its `id` with `phone_list_scheduled_tasks` (or from an earlier answer) and call
   `phone_schedule_task` with that `id`: it updates the same task, without creating a second one.
6. To stop one, call `phone_cancel_scheduled_task` with its `id` (or title when unambiguous).

The task keeps running on its schedule after the app is closed. A failed run shows a notification.
