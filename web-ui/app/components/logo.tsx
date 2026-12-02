import type { ComponentPropsWithRef } from "react";

export default function Logo(props: ComponentPropsWithRef<'svg'>) {
  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      viewBox="14 14 80 80"
      width="256"
      height="256"
      fill="none"
      stroke="currentColor"
      strokeLinecap="round"
      strokeLinejoin="round"
      {...props}
    >
      {/* Upper Yao diamond */}
      <path
        d="M54,21 L78,45 L54,69 L30,45 Z"
        strokeWidth="6.4"
      />
      {/* Lower interlocked Yao diamond */}
      <path
        d="M54,39 L78,63 L54,87 L30,63 Z"
        strokeWidth="6.4"
      />
      {/* Center core dot */}
      <circle
        cx="54"
        cy="54"
        r="5.5"
        fill="currentColor"
        stroke="none"
      />
    </svg>
  );
}
