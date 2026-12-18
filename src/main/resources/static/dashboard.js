'use strict';
const $ = id => document.getElementById(id);
const currency = new Intl.NumberFormat('en-IN',{style:'currency',currency:'INR'});
const money = paise => currency.format(paise / 100);
const date = iso => new Date(iso).toLocaleString('en-IN',{dateStyle:'medium',timeStyle:'short'});
const csrf = () => document.cookie.split('; ').find(c => c.startsWith('XSRF-TOKEN='))?.slice(11);
document.querySelector('[name=_csrf]').value = csrf();
let page = 0, revision = 0, timer;
const badge = status => {
  const span = document.createElement('span');
  span.className = 'badge ' + status;
  span.textContent = status[0] + status.slice(1).toLowerCase();
  return span;
};
async function api(path, body) {
  const response = await fetch('/api/' + path, body === undefined ? {} : {
    method:'POST', headers:{'Content-Type':'application/json','X-XSRF-TOKEN':csrf()},
    body:JSON.stringify(body)
  });
  if (response.status === 401 || response.status === 403) {
    location.assign('/login');
    throw Error('Please sign in again.');
  }
  if (!response.ok) throw Error(response.status === 409 ? 'Order changed. Reopen it and try again.' : 'Request failed ('+response.status+'). Refresh to check the current state.');
  return response.json();
}
async function load() {
  refreshOps();
  const ticket = ++revision;
  $('alert').textContent = '';
  try {
    const params = new URLSearchParams({q:$('query').value,status:$('filter').value,page});
    const [orders, totals] = await Promise.all([api('orders?'+params),api('summary')]);
    if (ticket !== revision) return;
    $('net').textContent = money(totals.netPaise);
    $('total').textContent = totals.orders;
    $('returned').textContent = money(totals.refundedPaise);
    $('failed').textContent = totals.failed;
    const rows = document.querySelector('tbody');
    rows.replaceChildren();
    for (const order of orders) {
      const row = rows.insertRow(), button = document.createElement('button');
      button.textContent = order.id.slice(0,8)+'…'+order.id.slice(-4);
      button.title = order.id;
      row.insertCell().append(button);
      row.insertCell().textContent = date(order.createdAt);
      row.insertCell().append(badge(order.status));
      row.insertCell().textContent = money(order.amountPaise);
      row.insertCell().textContent = money(order.netPaise);
      row.onclick = () => openOrder(order.id).catch(e => $('alert').textContent=e.message);
    }
    $('empty').hidden = !!orders.length;
    $('empty').textContent = totals.orders ? 'No more matching orders.' : 'Create your first order to get started.';
    $('prev').disabled = page === 0;
    $('next').disabled = orders.length < 10;
    $('page').textContent = 'Page '+(page+1);
  } catch(e) { if (ticket === revision) $('alert').textContent = e.message; }
}
$('prev').onclick = () => { page--; load(); };
$('next').onclick = () => { page++; load(); };
$('filter').onchange = () => { page=0; load(); };
$('query').oninput = () => { clearTimeout(timer); timer=setTimeout($('filter').onchange,250); };
$('refresh').onclick = load;
document.querySelectorAll('[data-close]').forEach(b => b.onclick=()=>b.closest('dialog').close());
$('create').onclick = () => {
  $('orderForm').querySelector('p').textContent = '';
  $('new').showModal();
  $('amount').select();
};
$('orderForm').onsubmit = async e => {
  e.preventDefault();
  const button = e.submitter;
  button.disabled=true;
  try {
    const order = await api('orders',{amountPaise:Math.round($('amount').valueAsNumber*100)});
    $('new').close();
    $('query').value = $('filter').value = '';
    page=0;
    load();
    await openOrder(order.id);
  } catch(e) { ($('new').open ? $('orderForm').querySelector('p') : $('alert')).textContent = e.message; }
  finally {button.disabled=false;}
};
let selection = 0;
async function openOrder(id, message='') {
  const current = ++selection, path = 'orders/'+id;
  const [order, history, ops] = await Promise.all([api(path),api(path+'/history'),api('ops/'+id)]);
  if (current !== selection) return;
  $('uuid').textContent=id;
  $('value').textContent=money(order.amountPaise);
  $('status').replaceChildren(badge(order.status));
  $('balance').textContent='Net '+money(order.netPaise)+' · '+order.creditCount+' credit(s) · '+money(order.refundedPaise)+' refunded';
  $('feedback').textContent=message;
  $('history').replaceChildren();
  if (!history.length) $('history').textContent='No events yet.';
  for (const item of history) {
    const line=document.createElement('article'), when=document.createElement('time'), key=document.createElement('code');
    when.textContent=date(item.at);
    key.textContent=item.eventId || 'Full refund';
    line.append(when,item.kind.replaceAll('_',' '),key);
    $('history').append(line);
  }
  $('actions').replaceChildren();
  function action(label, target, body, primary=false) {
    const button=document.createElement('button');
    button.textContent=label;
    if (primary) button.className='primary';
    button.onclick=async () => {
      if (!body && !confirm('Refund '+money(order.amountPaise)+' in full?')) return;
      const buttons=[...$('actions').children];
      buttons.forEach(b => b.disabled=true);
      try {
        const result=await api(target,body || {});
        load();
        if (current === selection && $('details').open)
          await openOrder(id,result.outcome.replaceAll('_',' ')+' · Net '+money(result.order.netPaise));
      } catch(e) { $('feedback').textContent=e.message; }
      finally {buttons.forEach(b => b.disabled=false);}
    };
    $('actions').append(button);
  }
  const event = (eventId='evt_'+crypto.randomUUID()) => ({eventId,orderId:id,amountPaise:order.amountPaise});
  const success='events/payment-succeeded', failure='events/payment-failed';
  showChecks(order,ops);
  if (!ops.check?.gatewayId && !order.creditCount) {
    action('Send success',success,event(),true);
    action('Simulate failure',failure,event());
  } else if (!ops.check?.gatewayId && order.status==='PAID') {
    action('Refund in full',path+'/refund',null,true);
    action('Try new event ID',success,event());
  }
  const last = history[0];
  if (!ops.check?.gatewayId && last?.eventId && order.status !== 'REFUNDED')
    action('Replay same event',last.kind==='FAILED'?failure:success,event(last.eventId));
  if (!$('details').open) $('details').showModal();
}


function item(tag,text) {
  const el=document.createElement(tag);
  el.textContent=text;
  return el;
}
function checkText(c) {
  return [c.state,c.reason,'Ledger '+money(c.netPaise),
    'Reported '+(c.reported==null?'—':money(c.reported)),
    c.nextCheck?'Next '+date(c.nextCheck):''].filter(Boolean).join(' · ');
}
const auditText=a=>date(a.at)+' · '+a.actor+' · '+a.action;
function rows(target,entries,format,empty) {
  target.replaceChildren();
  if (!entries.length) target.textContent=empty;
  for (const entry of entries) {
    const b=item('button',entry.id.slice(0,8)+' · '+format(entry));
    b.onclick=()=>openOrder(entry.id).catch(e=>$('alert').textContent=e.message);
    target.append(b);
  }
}
async function refreshOps() {
  try {
    const data=await api('ops'), m=data.metrics;
    const active=data.heartbeat && Date.now()-Date.parse(data.heartbeat)<30000;
    $('health').textContent=(active?'Worker active':'Check worker')+' · '+m.review+' to review · '+m.pending+' pending';
    $('insights').textContent='Last 7 days · '+m.orders+' new orders · '+(m.orders?(100*m.converted/m.orders).toFixed(1)+'% paid':'No conversions')+
      ' · '+money(m.net)+' net for those orders · '+(data.enabled?'Razorpay test enabled':'Simulator only');
    rows($('checks'),data.checks,checkText,'No checks yet. Open an order to compare its reported net amount.');
    rows($('log'),data.audit,auditText,'No activities recorded yet.');
  } catch(e) { $('health').textContent='Status unavailable'; }
}
$('sync').onclick=load;
$('ops').ontoggle=()=>{if ($('ops').open) refreshOps();};
setInterval(()=>{if (!document.hidden && $('ops').open) refreshOps();},15000);

function showChecks(order,data) {
  const box=$('compare'), c=data.check, base='ops/'+order.id;
  box.replaceChildren(item('b','Reconciliation'),item('div',c?checkText(c):'No comparison yet.'));
  $('orderAudit').replaceChildren(...data.audit.map(a=>item('article',auditText(a))));
  function control(label,fn) {
    const b=item('button',label);
    b.onclick=async()=>{
      b.disabled=true;
      try {await fn();} catch(e) {$('feedback').textContent=e.message;}
      finally {b.disabled=false;}
    };
    box.append(b);
  }
  async function enqueue(path,body) {
    await api(base+path,body);
    load();
    await openOrder(order.id,'Queued for verification.');
  }
  if (!c?.gatewayId) {
    control('Compare net',async()=>{
      const raw=prompt('Simulated gateway net in rupees',String(order.netPaise/100));
      if (raw===null) return;
      if (!/^\d{1,8}(\.\d{1,2})?$/.test(raw)) throw Error('Enter a positive amount or zero, up to two decimals.');
      await enqueue('/report',{netPaise:Math.round(Number(raw)*100)});
    });
  }
  if (c) control('Recheck',()=>enqueue('/recheck',{}));
  if (data.key && order.status==='PENDING' && order.amountPaise>=100 && (!c || c.gatewayId)) {
    control('Razorpay test',async()=>{
      if (!window.Razorpay) await new Promise((resolve,reject)=>{
        const script=document.createElement('script');
        script.src='https://checkout.razorpay.com/v1/checkout.js';
        script.onload=resolve;
        script.onerror=()=>reject(Error('Cannot load Razorpay Checkout.'));
        document.head.append(script);
      });
      const source=c || (await api(base+'/checkout',{})).check;
      const back=async message=>{
        load();
        await openOrder(order.id,message);
      };
      const checkout=new window.Razorpay({
        key:data.key,order_id:source.gatewayId,amount:order.amountPaise,currency:'INR',name:'OpsPilot test',
        handler:async result=>{
          try {
            await api(base+'/confirm',{paymentId:result.razorpay_payment_id,signature:result.razorpay_signature});
            await back('Signature verified. Checking capture.');
          } catch {await back('Verification failed. Review the gateway record.');}
        },
        modal:{ondismiss:()=>back('Checkout closed.')}
      });
      $('details').close();
      checkout.open();
    });
  }
  if (c && ['QUEUED','RETRY'].includes(c.state)) {
    const ticket=selection;
    setTimeout(async()=>{
      if (selection!==ticket || !$('details').open) return;
      try {
        await openOrder(order.id);
        load();
      } catch(e) { $('feedback').textContent=e.message; }
    },5000);
  }
}
load();
