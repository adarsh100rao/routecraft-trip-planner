import { useEffect, useRef, useState } from 'react';
import { CheckCircle2, Loader2, RotateCcw, Send, Sparkles, X } from 'lucide-react';
import { sendCopilotMessage } from '../api/tripApi';
import type { AgentChatTurn, TripResponse } from '../types/trip';

interface ChatMessage {
  id: string;
  role: 'user' | 'model';
  text: string;
  actionsTaken?: string[];
  error?: boolean;
}

interface Props {
  trip: TripResponse;
  activeDay: number;
  onTripUpdated: (trip: TripResponse) => void;
}

export function TripCopilotPanel({ trip, activeDay, onTripUpdated }: Props) {
  const [isOpen, setIsOpen] = useState(false);
  const [input, setInput] = useState('');
  const [isSending, setIsSending] = useState(false);
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const scrollRef = useRef<HTMLDivElement | null>(null);

  // Reset conversation when switching to a different trip
  useEffect(() => {
    setMessages([]);
    setInput('');
  }, [trip.tripId]);

  useEffect(() => {
    if (scrollRef.current) {
      scrollRef.current.scrollTop = scrollRef.current.scrollHeight;
    }
  }, [messages, isSending, isOpen]);

  const starterPrompts = [
    `Make Day ${activeDay} cheaper`,
    `Swap dinner on Day ${activeDay} for local street food`,
    `Make Day ${activeDay} more relaxed`,
    `What should I pack for this trip?`,
  ];

  const handleSend = async (rawText?: string) => {
    const text = (rawText ?? input).trim();
    if (!text || isSending) return;

    const history: AgentChatTurn[] = messages
      .filter((m) => !m.error)
      .slice(-8)
      .map((m) => ({ role: m.role, text: m.text }));

    const userMsg: ChatMessage = {
      id: `u-${Date.now()}`,
      role: 'user',
      text,
    };

    setMessages((prev) => [...prev, userMsg]);
    setInput('');
    setIsSending(true);

    try {
      const res = await sendCopilotMessage(trip.tripId, text, activeDay, history);
      const botMsg: ChatMessage = {
        id: `m-${Date.now()}`,
        role: 'model',
        text: res.reply,
        actionsTaken: res.actionsTaken,
      };
      setMessages((prev) => [...prev, botMsg]);
      if (res.modified && res.trip) {
        onTripUpdated(res.trip);
      }
    } catch (err) {
      setMessages((prev) => [
        ...prev,
        {
          id: `e-${Date.now()}`,
          role: 'model',
          text: err instanceof Error ? err.message : 'Something went wrong. Please try again.',
          error: true,
        },
      ]);
    } finally {
      setIsSending(false);
    }
  };

  if (!isOpen) {
    return (
      <button
        type="button"
        onClick={() => setIsOpen(true)}
        className="fixed bottom-5 right-5 z-40 inline-flex items-center gap-2 rounded-full bg-gradient-to-r from-[#FF6B4A] to-[#FFB547] px-4 py-3 text-sm font-bold text-[#1A0F0A] shadow-xl shadow-[#FF6B4A]/30 transition hover:scale-[1.03] hover:from-[#FF8566] hover:to-[#FFC366]"
      >
        <Sparkles className="h-4 w-4" />
        Trip Copilot
      </button>
    );
  }

  return (
    <div className="fixed bottom-5 right-5 z-50 flex h-[540px] max-h-[calc(100vh-3rem)] w-[390px] max-w-[calc(100vw-2rem)] flex-col overflow-hidden rounded-2xl border border-[#24304A] bg-[#131C2E]/95 shadow-2xl shadow-black/60 backdrop-blur-xl">
      {/* Header */}
      <div className="flex items-center justify-between border-b border-[#24304A] bg-[#0B1220]/80 px-4 py-3">
        <div className="flex items-center gap-2.5">
          <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-gradient-to-br from-[#FF6B4A]/25 to-[#FFB547]/20 text-[#FF6B4A] ring-1 ring-[#FF6B4A]/35">
            <Sparkles className="h-4 w-4" />
          </div>
          <div>
            <h3 className="text-sm font-semibold text-slate-100">Trip Copilot</h3>
            <p className="text-[11px] text-slate-400">
              Editing {trip.destination} · Day {activeDay}
            </p>
          </div>
        </div>

        <div className="flex items-center gap-1">
          {messages.length > 0 && (
            <button
              type="button"
              onClick={() => setMessages([])}
              className="rounded-lg p-1.5 text-slate-400 transition hover:bg-[#24304A]/60 hover:text-slate-100"
              title="Clear chat"
            >
              <RotateCcw className="h-3.5 w-3.5" />
            </button>
          )}
          <button
            type="button"
            onClick={() => setIsOpen(false)}
            className="rounded-lg p-1.5 text-slate-400 transition hover:bg-[#24304A]/60 hover:text-slate-100"
            title="Close Copilot"
          >
            <X className="h-4 w-4" />
          </button>
        </div>
      </div>

      {/* Messages */}
      <div ref={scrollRef} className="flex-1 space-y-3 overflow-y-auto px-4 py-3.5">
        {messages.length === 0 ? (
          <div className="space-y-3">
            <div className="rounded-xl border border-[#24304A] bg-[#0B1220]/75 p-3.5 text-xs leading-relaxed text-slate-300">
              Ask me to lock favorites, swap restaurants, cut costs, or re-optimize any day — I&apos;ll
              update your real itinerary and map automatically.
            </div>
            <div className="space-y-1.5">
              <div className="text-[11px] font-medium text-slate-400">Try asking:</div>
              <div className="flex flex-wrap gap-1.5">
                {starterPrompts.map((prompt) => (
                  <button
                    key={prompt}
                    type="button"
                    onClick={() => handleSend(prompt)}
                    className="rounded-xl border border-[#24304A] bg-[#0B1220]/80 px-3 py-1.5 text-left text-xs text-slate-300 transition hover:border-[#FF6B4A]/60 hover:text-[#FFB547]"
                  >
                    {prompt}
                  </button>
                ))}
              </div>
            </div>
          </div>
        ) : (
          messages.map((msg) => (
            <div
              key={msg.id}
              className={`flex flex-col ${msg.role === 'user' ? 'items-end' : 'items-start'}`}
            >
              <div
                className={`max-w-[88%] rounded-2xl px-3.5 py-2.5 text-xs leading-relaxed whitespace-pre-wrap ${
                  msg.role === 'user'
                    ? 'border border-[#FF6B4A]/45 bg-[#FF6B4A]/20 text-slate-100'
                    : msg.error
                    ? 'border border-rose-500/40 bg-rose-500/10 text-rose-300'
                    : 'border border-[#24304A] bg-[#0B1220]/90 text-slate-200'
                }`}
              >
                {msg.text}
              </div>

              {msg.actionsTaken && msg.actionsTaken.length > 0 && (
                <div className="mt-1.5 flex max-w-[92%] flex-wrap gap-1">
                  {msg.actionsTaken.map((action, idx) => (
                    <span
                      key={`${msg.id}-act-${idx}`}
                      className="inline-flex items-center gap-1 rounded-full border border-[#FFB547]/35 bg-[#FFB547]/15 px-2.5 py-0.5 text-[10px] font-medium text-[#FFB547]"
                    >
                      <CheckCircle2 className="h-2.5 w-2.5 shrink-0" />
                      {action}
                    </span>
                  ))}
                </div>
              )}
            </div>
          ))
        )}

        {isSending && (
          <div className="flex items-center gap-2 rounded-xl border border-[#24304A] bg-[#0B1220]/75 px-3 py-2 text-xs text-slate-300">
            <Loader2 className="h-3.5 w-3.5 animate-spin text-[#FF6B4A]" />
            Checking places & updating your route...
          </div>
        )}
      </div>

      {/* Input */}
      <form
        onSubmit={(e) => {
          e.preventDefault();
          handleSend();
        }}
        className="flex items-center gap-2 border-t border-[#24304A] bg-[#0B1220]/80 p-3"
      >
        <input
          type="text"
          value={input}
          onChange={(e) => setInput(e.target.value)}
          disabled={isSending}
          placeholder={`Ask about Day ${activeDay} or any stop...`}
          className="flex-1 rounded-xl border border-[#24304A] bg-[#131C2E] px-3 py-2 text-xs text-slate-100 placeholder-slate-500 focus:border-[#FF6B4A] focus:outline-none disabled:opacity-60"
        />
        <button
          type="submit"
          disabled={isSending || !input.trim()}
          className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-gradient-to-r from-[#FF6B4A] to-[#FFB547] text-[#1A0F0A] transition hover:from-[#FF8566] hover:to-[#FFC366] disabled:cursor-not-allowed disabled:opacity-40"
          aria-label="Send message"
        >
          <Send className="h-3.5 w-3.5" />
        </button>
      </form>
    </div>
  );
}
