import { definePlugin } from "@halo-dev/ui-shared";
import { markRaw } from "vue";
import IconGitBranch from "~icons/tabler/git-branch";
import "./style.css";

export default definePlugin({
  routes: [
    {
      parentName: "Root",
      route: {
        path: "/theme-worktree",
        name: "ThemeWorktreeRoot",
        meta: {
          title: "Theme Worktree",
          searchable: true,
          permissions: ["plugin:theme-worktree:manage"],
          menu: {
            name: "Worktree",
            group: "interface",
            icon: markRaw(IconGitBranch),
            priority: 30,
          },
        },
        children: [
          {
            path: "",
            name: "ThemeWorktreeList",
            component: () => import("./views/WorktreeList.vue"),
          },
        ],
      },
    },
  ],
});
